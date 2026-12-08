package com.akvicor.aitags.importer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.content.PatchUtils;
import run.halo.app.core.extension.content.Category;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.content.Snapshot;
import run.halo.app.core.extension.content.Tag;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Ref;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.security.HtmlSanitizer;
import com.akvicor.aitags.service.AssignContext;
import com.akvicor.aitags.service.CategoryAssignService;
import com.akvicor.aitags.service.OutlineExtractor;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 把勾选后的 Markdown 笔记批量落库为 Halo 文章：自动补齐分类 / 标签，
 * 按 slug 查重，新建草稿或更新已有文章，并按选项决定发布状态。
 *
 * <p>插件上下文无法注入主应用的 PostService，这里复用官方 MCP 插件同款链路：
 * 仅靠 {@link ReactiveExtensionClient} 直接创建 Post 与 Snapshot（base / head / release 快照）。
 */
@Component
public class ImporterService {

    private static final Logger log = LoggerFactory.getLogger(ImporterService.class);

    private final ReactiveExtensionClient client;
    private final CategoryAssignService categoryAssignService;

    public ImporterService(ReactiveExtensionClient client,
                           ExtensionGetter extensionGetter,
                           TagSettingService settingService) {
        this.client = client;
        this.categoryAssignService = new CategoryAssignService(client, extensionGetter, settingService);
    }

    /** 导入选项：全局是否发布、已存在是否更新、默认分类名、是否自动归入现有分类。 */
    public record Options(Boolean publish, Boolean updateExisting, String defaultCategory,
                          Boolean autoCategorize) {
        public static Options from(Boolean publish, Boolean updateExisting, String defaultCategory,
                                   Boolean autoCategorize) {
            return new Options(
                publish == null || publish,
                Boolean.TRUE.equals(updateExisting),
                StringUtils.hasText(defaultCategory) ? defaultCategory.trim() : null,
                autoCategorize == null || autoCategorize);
        }
    }

    public Mono<Map<String, Object>> importItems(List<ImporterItem> items, Options options) {
        if (items == null || items.isEmpty()) {
            return Mono.just(emptyReport());
        }
        return loadExistingIndex()
            .flatMap(existing -> Flux.fromIterable(items)
                .concatMap(item -> importOne(item, options, existing))
                .collectList()
                .map(ImporterService::buildReport));
    }

    private Mono<Map<String, Post>> loadExistingIndex() {
        return client.listAll(Post.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(p -> !Boolean.TRUE.equals(p.getSpec().getDeleted()))
            .collectList()
            .map(posts -> {
                Map<String, Post> index = new HashMap<>();
                for (Post p : posts) {
                    if (p.getSpec() != null && StringUtils.hasText(p.getSpec().getSlug())) {
                        index.put(p.getSpec().getSlug(), p);
                    }
                }
                return index;
            });
    }

    private Mono<Map<String, Object>> importOne(ImporterItem item, Options options, Map<String, Post> existing) {
        // 落库前对前端回传的 HTML 做白名单清洗，剥离脚本、事件属性与危险协议。
        item.setContent(HtmlSanitizer.sanitize(item.getContent()));
        String title = StringUtils.hasText(item.getTitle()) ? item.getTitle().trim() : "";
        if (!StringUtils.hasText(title)) {
            return Mono.just(detail(item, "failed", "缺少标题（frontmatter title 或文件名）"));
        }
        String slug = StringUtils.hasText(item.getSlug()) ? Slug.slugify(item.getSlug()) : Slug.fallbackSlug(title, item.getOrigin());
        Post found = existing.get(slug);

        if (found != null && !options.updateExisting()) {
            return Mono.just(detail(item, "skipped", "已存在，未开启更新"));
        }

        return currentOwner()
            .flatMap(owner -> resolveCategories(item, options)
                .flatMap(catNames -> resolveTags(item.getTags())
                    .map(tagNames -> Map.of("cats", catNames, "tags", tagNames, "owner", owner))))
            .flatMap(term -> {
                boolean publish = item.getPublish() == null ? options.publish() : item.getPublish();
                @SuppressWarnings("unchecked")
                List<String> cats = (List<String>) term.get("cats");
                @SuppressWarnings("unchecked")
                List<String> tags = (List<String>) term.get("tags");
                String owner = (String) term.get("owner");
                return found != null
                    ? updatePost(found, item, slug, publish, owner, cats, tags)
                    : createPost(item, slug, publish, owner, cats, tags);
            })
            .map(post -> detail(item, found != null ? "updated" : "created",
                found != null ? "已更新" : "已创建"))
            .onErrorResume(e -> {
                log.warn("导入文章《{}》失败：{}", title, e.getMessage());
                return Mono.just(detail(item, "failed", StringUtils.hasText(e.getMessage()) ? e.getMessage() : "导入异常"));
            });
    }

    /** 新建文章：先建 Post，再建基础快照，最后把 base / head（已发布时 release）快照引用写回 Post。 */
    private Mono<Post> createPost(ImporterItem item, String slug, boolean publish, String owner,
        List<String> cats, List<String> tags) {
        Post post = buildPost(item, slug, owner, publish, cats, tags);
        return client.create(post)
            .flatMap(created -> createBaseSnapshot(Ref.of(created), owner, item)
                .flatMap(snapshot -> {
                    String snapshotName = snapshot.getMetadata().getName();
                    return updateLatest(Post.class, created.getMetadata().getName(), latest -> {
                        Post.PostSpec spec = latest.getSpec();
                        spec.setBaseSnapshot(snapshotName);
                        spec.setHeadSnapshot(snapshotName);
                        if (publish) {
                            spec.setReleaseSnapshot(snapshotName);
                        }
                    });
                }));
    }

    /**
     * 更新已有文章：基于现有 base 快照生成新的 head 快照，再回写 Post 元数据与快照引用。
     *
     * <p>字段级保留：笔记未提供的封面、简介、分类、标签保持现有值，不被清空或替换；
     * 仅覆盖笔记明确给出的字段。发布状态同步写入 {@code spec.publish}，勾选直接发布时
     * 把新的 head 快照设为 release 快照。</p>
     */
    private Mono<Post> updatePost(Post found, ImporterItem item, String slug, boolean publish, String owner,
        List<String> cats, List<String> tags) {
        String baseName = found.getSpec().getBaseSnapshot();
        String headName = found.getSpec().getHeadSnapshot();
        boolean hasCategoryInput = item.getCategories() != null && !item.getCategories().isEmpty();
        boolean hasTagInput = item.getTags() != null && !item.getTags().isEmpty();
        return updateSnapshot(Ref.of(found), baseName, headName, owner, item)
            .flatMap(next -> {
                String nextName = next.getMetadata().getName();
                return updateLatest(Post.class, found.getMetadata().getName(), latest -> {
                    Post.PostSpec spec = latest.getSpec();
                    if (StringUtils.hasText(item.getTitle())) {
                        spec.setTitle(item.getTitle().trim());
                    }
                    spec.setSlug(slug);
                    // 封面：未提供则保留现有
                    if (StringUtils.hasText(item.getCover())) {
                        spec.setCover(item.getCover());
                    }
                    // 简介：未提供则保留现有摘录
                    if (StringUtils.hasText(item.getExcerpt())) {
                        Post.Excerpt excerpt = new Post.Excerpt();
                        excerpt.setRaw(item.getExcerpt());
                        excerpt.setAutoGenerate(Boolean.FALSE);
                        spec.setExcerpt(excerpt);
                    }
                    // 分类 / 标签：笔记明确给出才覆盖，否则保留现有
                    if (hasCategoryInput) {
                        spec.setCategories(cats);
                    }
                    if (hasTagInput) {
                        spec.setTags(tags);
                    }
                    spec.setHeadSnapshot(nextName);
                    // 同步发布状态；直接发布时把新 head 提升为 release 快照并记录发布时间；
                    // 转为草稿时清空发布快照引用与发布时间，避免草稿仍挂着已发布快照。
                    spec.setPublish(publish);
                    if (publish) {
                        spec.setReleaseSnapshot(nextName);
                        spec.setPublishTime(Instant.now());
                    } else {
                        spec.setReleaseSnapshot(null);
                        spec.setPublishTime(null);
                    }
                });
            });
    }

    private Post buildPost(ImporterItem item, String slug, String owner, boolean publish,
        List<String> cats, List<String> tags) {
        Post post = new Post();
        Metadata metadata = new Metadata();
        metadata.setName(Slug.safeName(slug));
        post.setMetadata(metadata);

        Post.PostSpec spec = new Post.PostSpec();
        spec.setTitle(StringUtils.hasText(item.getTitle()) ? item.getTitle().trim() : slug);
        spec.setSlug(slug);
        spec.setOwner(owner);
        spec.setAllowComment(Boolean.TRUE);
        spec.setVisible(Post.VisibleEnum.PUBLIC);
        spec.setPriority(0);
        spec.setCover(StringUtils.hasText(item.getCover()) ? item.getCover() : "");
        Post.Excerpt excerpt = new Post.Excerpt();
        excerpt.setRaw(StringUtils.hasText(item.getExcerpt()) ? item.getExcerpt() : "");
        excerpt.setAutoGenerate(Boolean.FALSE);
        spec.setExcerpt(excerpt);
        spec.setCategories(cats);
        spec.setTags(tags);
        spec.setHtmlMetas(List.of());
        spec.setTemplate("");
        spec.setDeleted(Boolean.FALSE);
        spec.setPinned(Boolean.FALSE);
        spec.setPublish(publish);
        if (publish) {
            spec.setPublishTime(Instant.now());
        }
        post.setSpec(spec);
        return post;
    }

    private Mono<Snapshot> createBaseSnapshot(Ref ref, String owner, ImporterItem item) {
        Snapshot snapshot = new Snapshot();
        Metadata metadata = new Metadata();
        metadata.setName(Slug.safeName(UUID.randomUUID().toString()));
        snapshot.setMetadata(metadata);

        Snapshot.SnapShotSpec spec = new Snapshot.SnapShotSpec();
        spec.setSubjectRef(ref);
        spec.setRawType("markdown");
        spec.setRawPatch(nullIfBlank(item.getRaw()));
        spec.setContentPatch(nullIfBlank(orContent(item)));
        spec.setLastModifyTime(Instant.now());
        spec.setOwner(owner);
        snapshot.setSpec(spec);
        Snapshot.addContributor(snapshot, owner);

        Map<String, String> annotations = new LinkedHashMap<>();
        annotations.put(Snapshot.KEEP_RAW_ANNO, "true");
        metadata.setAnnotations(annotations);
        return client.create(snapshot);
    }

    private Mono<Snapshot> updateSnapshot(Ref ref, String baseName, String headName, String owner, ImporterItem item) {
        return client.fetch(Snapshot.class, baseName)
            .switchIfEmpty(Mono.error(new IllegalStateException("基础快照不存在：" + baseName)))
            .flatMap(base -> {
                Snapshot next = new Snapshot();
                Metadata metadata = new Metadata();
                metadata.setName(Slug.safeName(UUID.randomUUID().toString()));
                next.setMetadata(metadata);

                Snapshot.SnapShotSpec spec = new Snapshot.SnapShotSpec();
                spec.setSubjectRef(ref);
                spec.setParentSnapshotName(headName);
                spec.setRawType("markdown");
                spec.setLastModifyTime(Instant.now());
                spec.setOwner(owner);
                spec.setRawPatch(PatchUtils.diffToJsonPatch(base.getSpec().getRawPatch(), nullIfBlank(item.getRaw())));
                spec.setContentPatch(PatchUtils.diffToJsonPatch(base.getSpec().getContentPatch(), nullIfBlank(orContent(item))));
                next.setSpec(spec);
                Snapshot.addContributor(next, owner);
                return client.create(next);
            });
    }

    private Mono<String> currentOwner() {
        return ReactiveSecurityContextHolder.getContext()
            .map(ctx -> {
                var auth = ctx.getAuthentication();
                return auth != null && StringUtils.hasText(auth.getName()) ? auth.getName() : "system";
            })
            .onErrorResume(e -> Mono.just("system"));
    }

    private String orContent(ImporterItem item) {
        return StringUtils.hasText(item.getContent()) ? item.getContent() : item.getRaw();
    }

    private String nullIfBlank(String value) {
        return StringUtils.hasText(value) ? value : "";
    }

    private <E extends Extension> Mono<E> updateLatest(Class<E> type, String name, Consumer<E> mutation) {
        return client.fetch(type, name)
            .switchIfEmpty(Mono.error(new IllegalStateException("文章不存在：" + name)))
            .flatMap(resource -> {
                mutation.accept(resource);
                return client.update(resource);
            });
    }

    private Mono<List<String>> resolveCategories(ImporterItem item, Options options) {
        LinkedHashSet<String> names = new LinkedHashSet<>(item.getCategories());
        if (StringUtils.hasText(options.defaultCategory())) {
            names.add(options.defaultCategory());
        }
        Mono<List<String>> ensured = names.isEmpty()
            ? Mono.just(List.of())
            : resolveTerms(names, true);
        AssignContext ctx = AssignContext.of(item.getTitle(), item.getTags(), item.getExcerpt(),
            OutlineExtractor.extract(item.getRaw()), item.getRaw(), item.getOrigin());
        Mono<String> auto = options.autoCategorize()
            ? categoryAssignService.assign(ctx, true)
            : Mono.just("");
        return Mono.zip(ensured, auto).map(tuple -> {
            LinkedHashSet<String> merged = new LinkedHashSet<>(tuple.getT1());
            if (StringUtils.hasText(tuple.getT2())) {
                merged.add(tuple.getT2());
            }
            return new ArrayList<>(merged);
        });
    }

    /** 现有分类列表（供前端下拉与归类参考）。 */
    public Mono<List<Map<String, Object>>> listCategories() {
        return categoryAssignService.listCategories();
    }

    private Mono<List<String>> resolveTags(List<String> tagNames) {
        if (tagNames == null || tagNames.isEmpty()) {
            return Mono.just(List.of());
        }
        return resolveTerms(new LinkedHashSet<>(tagNames), false);
    }

    private Mono<List<String>> resolveTerms(LinkedHashSet<String> displayNames, boolean isCategory) {
        return Flux.fromIterable(displayNames)
            .concatMap(name -> StringUtils.hasText(name) ? ensureTerm(name.trim(), isCategory) : Mono.<String>empty())
            .collectList();
    }

    private Mono<String> ensureTerm(String displayName, boolean isCategory) {
        if (isCategory) {
            return client.listAll(Category.class, ListOptions.builder().build(), Sort.unsorted())
                .filter(c -> displayName.equals(normalize(c.getSpec().getDisplayName()))
                    || displayName.equals(normalize(c.getSpec().getSlug())))
                .next()
                .map(c -> c.getMetadata().getName())
                .switchIfEmpty(Mono.defer(() -> createCategory(displayName)));
        }
        return client.listAll(Tag.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(t -> displayName.equals(normalize(t.getSpec().getDisplayName()))
                || displayName.equals(normalize(t.getSpec().getSlug())))
            .next()
            .map(t -> t.getMetadata().getName())
            .switchIfEmpty(Mono.defer(() -> createTag(displayName)));
    }

    private Mono<String> createCategory(String displayName) {
        Category category = new Category();
        Metadata metadata = new Metadata();
        metadata.setName("cat-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        category.setMetadata(metadata);
        Category.CategorySpec spec = new Category.CategorySpec();
        spec.setDisplayName(displayName);
        spec.setSlug(Slug.slugify(displayName));
        spec.setDescription("");
        spec.setPriority(0);
        category.setSpec(spec);
        return client.create(category).map(c -> c.getMetadata().getName());
    }

    private Mono<String> createTag(String displayName) {
        Tag tag = new Tag();
        Metadata metadata = new Metadata();
        metadata.setName("tag-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        tag.setMetadata(metadata);
        Tag.TagSpec spec = new Tag.TagSpec();
        spec.setDisplayName(displayName);
        spec.setSlug(Slug.slugify(displayName));
        tag.setSpec(spec);
        return client.create(tag).map(t -> t.getMetadata().getName());
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private Map<String, Object> detail(ImporterItem item, String status, String message) {
        Map<String, Object> d = new HashMap<>();
        d.put("title", item.getTitle());
        d.put("slug", item.getSlug());
        d.put("origin", item.getOrigin());
        d.put("status", status);
        d.put("message", message);
        return d;
    }

    private static Map<String, Object> emptyReport() {
        Map<String, Object> report = new HashMap<>();
        report.put("total", 0);
        report.put("created", 0);
        report.put("updated", 0);
        report.put("skipped", 0);
        report.put("failed", 0);
        report.put("details", List.of());
        return report;
    }

    private static Map<String, Object> buildReport(List<Map<String, Object>> details) {
        int created = 0, updated = 0, skipped = 0, failed = 0;
        for (Map<String, Object> d : details) {
            switch (String.valueOf(d.get("status"))) {
                case "created" -> created++;
                case "updated" -> updated++;
                case "skipped" -> skipped++;
                default -> failed++;
            }
        }
        Map<String, Object> report = new HashMap<>();
        report.put("total", details.size());
        report.put("created", created);
        report.put("updated", updated);
        report.put("skipped", skipped);
        report.put("failed", failed);
        report.put("details", details);
        return report;
    }
}
