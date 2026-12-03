package com.akvicor.aitags.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.content.Tag;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 分类校准：对全部已发布文章重新判定大类并覆盖归属。
 * 判定走 {@link CategoryAssignService}（规则优先，AI 兜底，不中归默认分类）。
 * 信号取自标题、标签、简介与目录大纲，长正文仅兜底。
 */
public class CategoryRecategorizeService {

    private static final Logger log = LoggerFactory.getLogger(CategoryRecategorizeService.class);

    private final ReactiveExtensionClient client;
    private final PostContentService postContentService;
    private final CategoryAssignService assignService;

    public CategoryRecategorizeService(ReactiveExtensionClient client,
                                       PostContentService postContentService,
                                       CategoryAssignService assignService) {
        this.client = client;
        this.postContentService = postContentService;
        this.assignService = assignService;
    }

    public Mono<Map<String, Object>> recategorize() {
        return client.listAll(Post.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(post -> !Boolean.TRUE.equals(post.getSpec().getDeleted()))
            .concatMap(this::processOne)
            .collectList()
            .map(this::buildReport);
    }

    /**
     * 对单篇文章归类，返回状态与原因，供合并补齐端点逐篇复用。
     */
    public Mono<Map<String, Object>> categorizeOne(Post post) {
        return processOne(post).map(detail -> {
            detail.put("name", post.getMetadata().getName());
            return detail;
        });
    }

    private Mono<Map<String, Object>> processOne(Post post) {
        String postName = post.getMetadata().getName();
        String title = post.getSpec().getTitle();
        String slug = post.getSpec().getSlug();
        List<String> existing = post.getSpec().getCategories();
        List<String> tagNames = post.getSpec().getTags();
        String excerpt = readExcerpt(post);

        return loadContent(postName)
            .map(wrapper -> wrapper == null ? "" : extractBody(wrapper))
            .defaultIfEmpty("")
            .flatMap(body -> {
                String headings = OutlineExtractor.extract(body);
                return tagDisplayIndex().map(index -> {
                    List<String> tags = tagNames == null ? List.of()
                        : tagNames.stream().map(n -> index.getOrDefault(n, n)).toList();
                    return AssignContext.of(title, tags, excerpt, headings, body, slug);
                });
            })
            .flatMap(ctx -> assignService.assign(ctx, true))
            .flatMap(categoryName -> {
                if (!StringUtils.hasText(categoryName)) {
                    return Mono.just(detail(title, slug, "failed", "未匹配到可用分类", null));
                }
                boolean unchanged = existing != null && existing.size() == 1
                    && categoryName.equals(existing.get(0));
                return writeCategory(postName, categoryName)
                    .thenReturn(detail(title, slug, "assigned",
                        unchanged ? "归类保持不变" : "已重新归类", categoryName));
            })
            .onErrorResume(e -> {
                log.warn("文章 [{}] 分类校准失败：{}", title, e.getMessage());
                return Mono.just(detail(title, slug, "failed", e.getMessage(), null));
            });
    }

    private Mono<Map<String, String>> tagDisplayIndex() {
        return client.listAll(Tag.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .map(list -> {
                Map<String, String> index = new HashMap<>();
                for (Tag t : list) {
                    if (t.getSpec() != null && t.getMetadata() != null
                        && StringUtils.hasText(t.getSpec().getDisplayName())) {
                        index.put(t.getMetadata().getName(), t.getSpec().getDisplayName());
                    }
                }
                return index;
            });
    }

    private Mono<ContentWrapper> loadContent(String postName) {
        return postContentService.getReleaseContent(postName)
            .onErrorResume(e -> {
                log.debug("读取发布正文失败，退回草稿正文：{}", e.getMessage());
                return postContentService.getHeadContent(postName);
            })
            .onErrorResume(e -> {
                log.warn("读取文章正文失败：{}", e.getMessage());
                return Mono.empty();
            });
    }

    private String extractBody(ContentWrapper wrapper) {
        if (wrapper == null) {
            return "";
        }
        String raw = wrapper.getRaw();
        if (!StringUtils.hasText(raw)) {
            raw = wrapper.getContent();
        }
        return raw == null ? "" : raw;
    }

    private String readExcerpt(Post post) {
        if (post.getSpec() == null || post.getSpec().getExcerpt() == null) {
            return "";
        }
        String raw = post.getSpec().getExcerpt().getRaw();
        return raw == null ? "" : raw;
    }

    private Mono<Post> writeCategory(String postName, String categoryName) {
        return client.fetch(Post.class, postName)
            .flatMap(latest -> {
                latest.getSpec().setCategories(List.of(categoryName));
                return client.update(latest);
            })
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance));
    }

    private Map<String, Object> detail(String title, String slug, String status,
                                       String message, String category) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("title", title);
        d.put("slug", slug);
        d.put("status", status);
        d.put("message", message);
        d.put("category", category);
        return d;
    }

    private Map<String, Object> buildReport(List<Map<String, Object>> details) {
        int assigned = 0, skipped = 0, failed = 0;
        for (Map<String, Object> d : details) {
            switch (String.valueOf(d.get("status"))) {
                case "assigned" -> assigned++;
                case "skipped" -> skipped++;
                default -> failed++;
            }
        }
        Map<String, Object> report = new HashMap<>();
        report.put("total", details.size());
        report.put("assigned", assigned);
        report.put("skippedExisting", skipped);
        report.put("failed", failed);
        report.put("details", details);
        return report;
    }
}
