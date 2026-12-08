package com.akvicor.aitags.endpoint;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.security.TaskRegistry;
import com.akvicor.aitags.service.CategoryAssignService;
import com.akvicor.aitags.service.CategoryDescriptionService;
import com.akvicor.aitags.service.CategoryRecategorizeService;
import com.akvicor.aitags.service.CoverGenerationService;
import com.akvicor.aitags.service.SummaryGenerationService;
import com.akvicor.aitags.service.TagGenerationService;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 后台管理接口：统计缺失封面 / 简介的已发布文章，并支持一键批量补齐历史文章。
 * 派发后各篇由对应服务异步生成，接口立即返回；服务内部仍会跳过已有封面或手写摘要。
 */
@Component
public class AdminEndpoint implements CustomEndpoint {

    private static final Duration DISPATCH_INTERVAL = Duration.ofMillis(200);

    private final ReactiveExtensionClient client;
    private final CoverGenerationService coverService;
    private final SummaryGenerationService summaryService;
    private final TagGenerationService tagService;
    private final CategoryRecategorizeService recategorizeService;
    private final CategoryDescriptionService descriptionService;
    private final TaskRegistry taskRegistry;

    /** 实时进度表：key 为文章 name，value 为含 cover/summary/category/tag 四维状态的明细。 */
    private final Map<String, Map<String, Object>> progress = new ConcurrentHashMap<>();
    private volatile boolean backfillRunning = false;

    public AdminEndpoint(ReactiveExtensionClient client,
                         CoverGenerationService coverService,
                         SummaryGenerationService summaryService,
                         TagGenerationService tagService,
                         PostContentService postContentService,
                         ExtensionGetter extensionGetter,
                         TagSettingService settingService,
                         TaskRegistry taskRegistry) {
        this.client = client;
        this.coverService = coverService;
        this.summaryService = summaryService;
        this.tagService = tagService;
        CategoryAssignService assignService = new CategoryAssignService(client, extensionGetter, settingService);
        this.recategorizeService = new CategoryRecategorizeService(client, postContentService, assignService);
        this.descriptionService = new CategoryDescriptionService(client, extensionGetter, settingService);
        this.taskRegistry = taskRegistry;
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.aitags.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route(RequestPredicates.GET("/stats"), this::stats)
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill"), this::backfill))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/all"), this::backfillAll))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/all/async"), this::backfillAllAsync))
            .and(RouterFunctions.route(RequestPredicates.GET("/backfill/progress"), this::progress))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/cover-summary"), this::backfillCoverSummary))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/categories"), this::recategorize))
            .and(RouterFunctions.route(RequestPredicates.POST("/categories/describe"), this::describeCategories))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/tags"), this::backfillTags))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/tags/{name}"), this::backfillTagOne))
            .and(RouterFunctions.route(RequestPredicates.POST("/backfill/{name}"), this::backfillOne));
    }

    /** 分类校准：仅给空分类文章补齐大类，已有分类不动。 */
    private Mono<ServerResponse> recategorize(ServerRequest request) {
        return recategorizeService.recategorize()
            .flatMap(report -> ServerResponse.ok().bodyValue(report));
    }

    /** AI 补全全部分类的收录口径描述；force=1 时覆盖已有描述。 */
    private Mono<ServerResponse> describeCategories(ServerRequest request) {
        boolean force = request.queryParam("force").map(Boolean::parseBoolean).orElse(false);
        return descriptionService.describeAll(force)
            .flatMap(report -> ServerResponse.ok().bodyValue(report));
    }

    /** 一键补齐：逐篇并行处理封面、简介、分类、标签，返回一张合并报告。 */
    private Mono<ServerResponse> backfillAll(ServerRequest request) {
        return listPublished()
            .collectList()
            .flatMap(posts -> Flux.fromIterable(posts)
                .flatMap(post -> {
                    String name = post.getMetadata().getName();
                    Mono<Map<String, Object>> tagMono = hasTags(post)
                        ? Mono.just(skipStatus("已有标签，保持不动"))
                        : tagService.backfillOne(name);
                    return Mono.zip(
                            coverService.backfillOne(name),
                            summaryService.backfillOne(name),
                            tagMono,
                            recategorizeService.categorizeOne(post)
                        )
                        .map(tuple -> {
                            Map<String, Object> detail = new HashMap<>();
                            detail.put("name", name);
                            detail.put("title", post.getSpec().getTitle());
                            detail.put("cover", tuple.getT1());
                            detail.put("summary", tuple.getT2());
                            detail.put("tag", tuple.getT3());
                            detail.put("category", tuple.getT4());
                            return detail;
                        });
                }, 3)
                .collectList()
                .map(details -> buildAllReport(posts.size(), details)))
            .flatMap(report -> ServerResponse.ok().bodyValue(report));
    }

    /** 异步触发一键补齐：后台并发处理，立即返回；进度写入内存进度表供前端轮询。 */
    private Mono<ServerResponse> backfillAllAsync(ServerRequest request) {
        if (backfillRunning) {
            return ServerResponse.ok().bodyValue(Map.of("started", false, "running", true));
        }
        return listPublished()
            .collectList()
            .flatMap(posts -> {
                progress.clear();
                List<Post> pendingPosts = new ArrayList<>();
                for (Post post : posts) {
                    String name = post.getMetadata().getName();
                    Map<String, Object> detail = new HashMap<>();
                    detail.put("name", name);
                    detail.put("title", post.getSpec().getTitle());
                    detail.put("cover", missingCover(post) ? pendingStatus() : skipStatus("已有封面，保持不动"));
                    detail.put("summary", missingSummary(post) ? pendingStatus() : skipStatus("已有简介，保持不动"));
                    detail.put("category", missingCategory(post) ? pendingStatus() : skipStatus("已有分类，保持不动"));
                    detail.put("tag", hasTags(post) ? skipStatus("已有标签，保持不动") : pendingStatus());
                    if (isAnyPending(detail)) {
                        progress.put(name, detail);
                        pendingPosts.add(post);
                    }
                }
                backfillRunning = true;
                Mono<Void> pipeline = Flux.fromIterable(pendingPosts)
                    .flatMap(this::processPostLive, 3)
                    .then()
                    .doOnTerminate(() -> backfillRunning = false);
                // 订阅登记到任务注册表，插件禁用 / 卸载时统一取消
                taskRegistry.subscribe(pipeline, v -> { }, e -> { });
                return ServerResponse.ok().bodyValue(Map.of(
                    "started", true,
                    "total", posts.size(),
                    "pending", pendingPosts.size()));
            });
    }

    /** 轮询实时进度：返回是否仍在运行，以及各篇四维度当前状态。 */
    private Mono<ServerResponse> progress(ServerRequest request) {
        List<Map<String, Object>> details = new ArrayList<>(progress.values());
        Map<String, Object> body = new HashMap<>();
        body.put("running", backfillRunning);
        body.put("total", details.size());
        body.put("details", details);
        return ServerResponse.ok().bodyValue(body);
    }

    private Mono<Void> processPostLive(Post post) {
        String name = post.getMetadata().getName();
        Map<String, Object> detail = progress.get(name);
        Mono<Map<String, Object>> coverMono = resolvePart(detail, "cover", () -> coverService.backfillOne(name));
        Mono<Map<String, Object>> summaryMono = resolvePart(detail, "summary", () -> summaryService.backfillOne(name));
        Mono<Map<String, Object>> tagMono = resolvePart(detail, "tag", () -> tagService.backfillOne(name));
        Mono<Map<String, Object>> categoryMono = resolvePart(detail, "category", () -> recategorizeService.categorizeOne(post));
        return Mono.zip(coverMono, summaryMono, tagMono, categoryMono)
            .doOnNext(t -> {
                detail.put("cover", t.getT1());
                detail.put("summary", t.getT2());
                detail.put("tag", t.getT3());
                detail.put("category", t.getT4());
            })
            .then();
    }

    /** 仅处理 pending 维度：先置 processing，再调服务；异常兜底为 failed。已有维度原样保留。 */
    private Mono<Map<String, Object>> resolvePart(Map<String, Object> detail, String part,
                                                  Supplier<Mono<Map<String, Object>>> action) {
        @SuppressWarnings("unchecked")
        Map<String, Object> cur = (Map<String, Object>) detail.get(part);
        if (!"pending".equals(cur.get("status"))) {
            return Mono.just(cur);
        }
        detail.put(part, processingStatus());
        return action.get()
            .onErrorResume(e -> Mono.just(failStatus(e.getMessage())));
    }

    private boolean isAnyPending(Map<String, Object> detail) {
        for (String part : List.of("cover", "summary", "category", "tag")) {
            Object v = detail.get(part);
            if (v instanceof Map && "pending".equals(((Map<String, Object>) v).get("status"))) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> pendingStatus() {
        Map<String, Object> d = new HashMap<>();
        d.put("status", "pending");
        d.put("message", "待补齐");
        return d;
    }

    private Map<String, Object> processingStatus() {
        Map<String, Object> d = new HashMap<>();
        d.put("status", "processing");
        d.put("message", "生成中…");
        return d;
    }

    private Map<String, Object> failStatus(String message) {
        Map<String, Object> d = new HashMap<>();
        d.put("status", "failed");
        d.put("message", StringUtils.hasText(message) ? message : "生成失败");
        return d;
    }

    private boolean hasTags(Post post) {
        List<String> tags = post.getSpec().getTags();
        return tags != null && !tags.isEmpty();
    }

    private Map<String, Object> skipStatus(String message) {
        Map<String, Object> d = new HashMap<>();
        d.put("status", "skipped");
        d.put("message", message);
        return d;
    }

    private Map<String, Object> buildAllReport(int total, List<Map<String, Object>> details) {
        Map<String, Object> report = new HashMap<>();
        report.put("total", total);
        report.put("coverFilled", countStatus(details, "cover", "filled"));
        report.put("coverSkipped", countStatus(details, "cover", "skipped"));
        report.put("coverFailed", countStatus(details, "cover", "failed"));
        report.put("summaryFilled", countStatus(details, "summary", "filled"));
        report.put("summarySkipped", countStatus(details, "summary", "skipped"));
        report.put("summaryFailed", countStatus(details, "summary", "failed"));
        report.put("categoryAssigned", countStatus(details, "category", "assigned"));
        report.put("categorySkipped", countStatus(details, "category", "skipped"));
        report.put("categoryFailed", countStatus(details, "category", "failed"));
        report.put("tagTagged", countStatus(details, "tag", "tagged"));
        report.put("tagSkipped", countStatus(details, "tag", "skipped"));
        report.put("tagFailed", countStatus(details, "tag", "failed"));
        report.put("details", details);
        return report;
    }

    /** 批量补齐封面与简介：逐篇返回封面、简介各自的补齐状态与原因。 */
    private Mono<ServerResponse> backfillCoverSummary(ServerRequest request) {
        return listPublished()
            .collectList()
            .flatMap(posts -> Flux.fromIterable(posts)
                .flatMap(post -> {
                    String name = post.getMetadata().getName();
                    return Mono.zip(
                            coverService.backfillOne(name),
                            summaryService.backfillOne(name)
                        )
                        .map(tuple -> {
                            Map<String, Object> detail = new HashMap<>();
                            detail.put("name", name);
                            detail.put("title", post.getSpec().getTitle());
                            detail.put("cover", tuple.getT1());
                            detail.put("summary", tuple.getT2());
                            return detail;
                        });
                }, 3)
                .collectList()
                .map(details -> buildCsReport(posts.size(), details)))
            .flatMap(report -> ServerResponse.ok().bodyValue(report));
    }

    private Map<String, Object> buildCsReport(int total, List<Map<String, Object>> details) {
        Map<String, Object> report = new HashMap<>();
        report.put("total", total);
        report.put("coverFilled", countStatus(details, "cover", "filled"));
        report.put("coverSkipped", countStatus(details, "cover", "skipped"));
        report.put("coverFailed", countStatus(details, "cover", "failed"));
        report.put("summaryFilled", countStatus(details, "summary", "filled"));
        report.put("summarySkipped", countStatus(details, "summary", "skipped"));
        report.put("summaryFailed", countStatus(details, "summary", "failed"));
        report.put("details", details);
        return report;
    }

    @SuppressWarnings("unchecked")
    private long countStatus(List<Map<String, Object>> details, String part, String status) {
        return details.stream()
            .filter(d -> {
                Object partObj = d.get(part);
                return partObj instanceof Map
                    && status.equals(((Map<String, Object>) partObj).get("status"));
            })
            .count();
    }

    /** 批量补齐标签：已有标签的文章保持不动，无标签者由 AI 提炼后合并追加。 */
    private Mono<ServerResponse> backfillTags(ServerRequest request) {
        return listPublished()
            .collectList()
            .flatMap(posts -> Flux.fromIterable(posts)
                .concatMap(this::tagBackfillDetail)
                .collectList()
                .map(details -> buildTagReport(posts.size(), details)))
            .flatMap(report -> ServerResponse.ok().bodyValue(report));
    }

    /** 单篇补齐标签：对指定文章重新提炼并与原有标签合并去重回写。 */
    private Mono<ServerResponse> backfillTagOne(ServerRequest request) {
        String name = request.pathVariable("name");
        return client.fetch(Post.class, name)
            .filter(this::isPublished)
            .flatMap(post -> tagService.backfillOne(name)
                .map(detail -> {
                    Map<String, Object> d = new HashMap<>(detail);
                    d.put("name", name);
                    d.put("title", post.getSpec().getTitle());
                    return d;
                }))
            .flatMap(detail -> ServerResponse.ok().bodyValue(detail))
            .switchIfEmpty(ServerResponse.notFound().build());
    }

    private Mono<Map<String, Object>> tagBackfillDetail(Post post) {
        String name = post.getMetadata().getName();
        String title = post.getSpec().getTitle();
        boolean hasTags = post.getSpec().getTags() != null && !post.getSpec().getTags().isEmpty();
        if (hasTags) {
            Map<String, Object> d = new HashMap<>();
            d.put("name", name);
            d.put("title", title);
            d.put("status", "skipped");
            d.put("message", "已有标签，保持不动");
            return Mono.just(d);
        }
        return tagService.backfillOne(name)
            .map(result -> {
                Map<String, Object> d = new HashMap<>(result);
                d.put("name", name);
                d.put("title", title);
                return d;
            });
    }

    private Map<String, Object> buildTagReport(int total, List<Map<String, Object>> details) {
        long tagged = details.stream().filter(d -> "tagged".equals(d.get("status"))).count();
        long skipped = details.stream().filter(d -> "skipped".equals(d.get("status"))).count();
        long failed = details.stream().filter(d -> "failed".equals(d.get("status"))).count();
        Map<String, Object> report = new HashMap<>();
        report.put("total", total);
        report.put("tagged", tagged);
        report.put("skipped", skipped);
        report.put("failed", failed);
        report.put("details", details);
        return report;
    }

    private Mono<ServerResponse> stats(ServerRequest request) {
        return listPublished()
            .collectList()
            .map(this::buildStats)
            .flatMap(body -> ServerResponse.ok().bodyValue(body));
    }

    private Mono<ServerResponse> backfill(ServerRequest request) {
        return listPublished()
            .collectList()
            .flatMap(posts -> Flux.fromIterable(posts)
                .delayElements(DISPATCH_INTERVAL)
                .doOnNext(this::dispatchPost)
                .then(Mono.just(posts.size())))
            .flatMap(count -> ServerResponse.ok()
                .bodyValue(Map.of("dispatched", count)));
    }

    /**
     * 对单篇文章补齐缺失的封面与简介；文章不存在或未发布时返回 404。
     */
    private Mono<ServerResponse> backfillOne(ServerRequest request) {
        String name = request.pathVariable("name");
        return client.fetch(Post.class, name)
            .filter(this::isPublished)
            .map(post -> {
                dispatchPost(post);
                return post;
            })
            .flatMap(post -> ServerResponse.ok().bodyValue(Map.of("dispatched", 1, "name", name)))
            .switchIfEmpty(ServerResponse.notFound().build());
    }

    private Map<String, Object> buildStats(List<Post> posts) {
        List<Map<String, String>> missingCover = new ArrayList<>();
        List<Map<String, String>> missingSummary = new ArrayList<>();
        int missingCategory = 0;
        int missingTag = 0;
        for (Post post : posts) {
            String name = post.getMetadata().getName();
            String title = post.getSpec().getTitle();
            if (missingCover(post)) {
                missingCover.add(missingCoverItem(name, title));
            }
            if (missingSummary(post)) {
                missingSummary.add(missingSummaryItem(name, title));
            }
            if (missingCategory(post)) {
                missingCategory++;
            }
            if (!hasTags(post)) {
                missingTag++;
            }
        }
        Map<String, Object> body = new HashMap<>();
        body.put("total", posts.size());
        body.put("missingCoverCount", missingCover.size());
        body.put("missingSummaryCount", missingSummary.size());
        body.put("missingCategoryCount", missingCategory);
        body.put("missingTagCount", missingTag);
        body.put("missingCover", missingCover);
        body.put("missingSummary", missingSummary);
        return body;
    }

    private void dispatchPost(Post post) {
        String name = post.getMetadata().getName();
        if (missingCover(post)) {
            coverService.onPublished(name);
        }
        if (missingSummary(post)) {
            summaryService.onPublished(name);
        }
    }

    private Flux<Post> listPublished() {
        return client.listAll(Post.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(this::isPublished);
    }

    private boolean isPublished(Post post) {
        if (post == null || post.getSpec() == null) {
            return false;
        }
        if (Boolean.TRUE.equals(post.getSpec().getDeleted())) {
            return false;
        }
        return !Boolean.FALSE.equals(post.getSpec().getPublish());
    }

    private boolean missingCover(Post post) {
        return !StringUtils.hasText(post.getSpec().getCover());
    }

    private boolean missingSummary(Post post) {
        Post.Excerpt excerpt = post.getSpec().getExcerpt();
        String raw = excerpt == null ? null : excerpt.getRaw();
        return !StringUtils.hasText(raw);
    }

    /** 分类维度：未绑定任何分类的文章才算缺分类；已绑分类（含兜底）保持不动。 */
    private boolean missingCategory(Post post) {
        List<String> categories = post.getSpec().getCategories();
        return categories == null || categories.isEmpty();
    }

    private Map<String, String> missingCoverItem(String name, String title) {
        Map<String, String> item = new HashMap<>();
        item.put("name", name);
        item.put("title", title);
        return item;
    }

    private Map<String, String> missingSummaryItem(String name, String title) {
        Map<String, String> item = new HashMap<>();
        item.put("name", name);
        item.put("title", title);
        return item;
    }
}
