package com.akvicor.aitags.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.content.Tag;
import run.halo.app.core.extension.content.Tag.TagSpec;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.aifoundation.chat.GenerateTextResult;
import run.halo.aifoundation.chat.LanguageModel;

import com.akvicor.aitags.security.TaskRegistry;
import com.akvicor.aitags.setting.TagSettings;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 依据文章标题与正文，调用 AI Foundation 语言模型提炼标签，
 * 与原有标签合并去重后回写；标签库中不存在的标签自动创建。
 */
@Component
public class TagGenerationService {

    private static final Logger log = LoggerFactory.getLogger(TagGenerationService.class);

    private static final int MAX_BODY_LENGTH = 4000;
    private static final int MAX_OUTPUT_TOKENS = 200;

    private static final String SYSTEM_PROMPT = """
        你是博客标签提炼助手。阅读文章标题与正文，提炼最能代表文章主题的标签。要求：
        1. 标签为简短主题词（中文或英文），不要写成句子；
        2. 只输出标签本身，多个标签用英文逗号分隔；
        3. 不要编号、不要解释、不要标点修饰、不要输出 JSON 或代码块。""";

    private static final Pattern SPLIT_PATTERN = Pattern.compile("[,，、;；|/\\n\\t]+");
    private static final Pattern BRACKET_PATTERN = Pattern.compile("[\\[\\]\\{\\}\"“”'`]");
    private static final Pattern SLUG_PATTERN = Pattern.compile("[^a-z0-9]+");

    private final ReactiveExtensionClient client;
    private final PostContentService postContentService;
    private final ExtensionGetter extensionGetter;
    private final TagSettingService settingService;
    private final TaskRegistry taskRegistry;

    public TagGenerationService(ReactiveExtensionClient client,
                                PostContentService postContentService,
                                ExtensionGetter extensionGetter,
                                TagSettingService settingService,
                                TaskRegistry taskRegistry) {
        this.client = client;
        this.postContentService = postContentService;
        this.extensionGetter = extensionGetter;
        this.settingService = settingService;
        this.taskRegistry = taskRegistry;
    }

    /**
     * 文章发布后异步触发，不阻塞发布流程。
     */
    public void onPublished(String postName) {
        taskRegistry.subscribe(
            backfillOne(postName),
            ok -> log.info("文章 [{}] 自动标签完成", postName),
            err -> log.error("文章 [{}] 自动标签失败", postName, err)
        );
    }

    /**
     * 手动补齐单篇标签：提炼后与原有标签合并去重回写，返回补齐结果。
     * 供后台批量/单篇补齐端点复用。
     */
    public Mono<Map<String, Object>> backfillOne(String postName) {
        return Mono.zip(
                client.fetch(Post.class, postName),
                loadContent(postName),
                settingService.getSettings()
            )
            .flatMap(tuple -> process(tuple.getT1(), tuple.getT2(), tuple.getT3()))
            .map(tags -> {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("status", "tagged");
                d.put("tags", tags);
                d.put("message", "已补充标签");
                return d;
            })
            .onErrorResume(e -> {
                log.warn("文章 [{}] 标签补齐失败：{}", postName, e.getMessage());
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("status", "failed");
                d.put("message", e.getMessage());
                return Mono.just(d);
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

    private Mono<List<String>> process(Post post, ContentWrapper wrapper, TagSettings settings) {
        if (post == null || post.getSpec() == null) {
            return Mono.just(List.of());
        }
        if (Boolean.TRUE.equals(post.getSpec().getDeleted())) {
            return Mono.just(List.of());
        }

        String title = post.getSpec().getTitle();
        String body = extractBody(wrapper);
        if (!StringUtils.hasText(title) && !StringUtils.hasText(body)) {
            log.info("文章正文与标题均为空，跳过标签提炼");
            return Mono.just(List.of());
        }

        String postName = post.getMetadata().getName();

        return resolveModel(settings)
            .flatMap(model -> ModelRetry.withRetry(model.generateText(buildRequest(title, body, settings))))
            .map(this::resultText)
            .map(text -> parseTags(text, settings.getMaxTags()))
            .flatMap(this::resolveTagNames)
            .flatMap(newTagNames -> writeTags(postName, newTagNames));
    }

    /**
     * 回写前重新拉取最新文章，避免流程期间的并发更新导致乐观锁冲突；
     * 若仍遇版本冲突，退避后重试一次（重试会重新拉取最新实体）。
     */
    private Mono<List<String>> writeTags(String postName, List<String> newTagNames) {
        return client.fetch(Post.class, postName)
            .flatMap(latest -> {
                List<String> existing = nullSafeList(latest.getSpec().getTags());
                List<String> merged = merge(existing, newTagNames);
                latest.getSpec().setTags(merged);
                return client.update(latest).thenReturn(merged);
            })
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance));
    }

    private String extractBody(ContentWrapper wrapper) {
        if (wrapper == null) {
            return "";
        }
        String raw = wrapper.getRaw();
        if (!StringUtils.hasText(raw)) {
            raw = wrapper.getContent();
        }
        if (raw == null) {
            return "";
        }
        return raw.length() > MAX_BODY_LENGTH ? raw.substring(0, MAX_BODY_LENGTH) : raw;
    }

    private Mono<LanguageModel> resolveModel(TagSettings settings) {
        return extensionGetter.getEnabledExtension(AiModelService.class)
            .flatMap(service -> {
                String modelName = settings.getModelName();
                return StringUtils.hasText(modelName)
                    ? service.languageModel(modelName)
                    : service.languageModel();
            });
    }

    private GenerateTextRequest buildRequest(String title, String body, TagSettings settings) {
        StringBuilder prompt = new StringBuilder();
        if (StringUtils.hasText(title)) {
            prompt.append("文章标题：").append(title.trim()).append("\n\n");
        }
        prompt.append("正文：").append(body == null ? "" : body.trim());
        return GenerateTextRequest.builder()
            .system(SYSTEM_PROMPT)
            .prompt(prompt.toString())
            .maxOutputTokens(MAX_OUTPUT_TOKENS)
            .temperature(settings.getTemperature())
            .build();
    }

    private String resultText(GenerateTextResult result) {
        if (result == null) {
            return "";
        }
        String text = result.getText();
        if (!StringUtils.hasText(text)) {
            text = result.getOutputText();
        }
        return text == null ? "" : text;
    }

    /**
     * 解析模型输出为去重、限长的标签词列表。
     */
    private List<String> parseTags(String text, int maxTags) {
        List<String> tags = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return tags;
        }
        String cleaned = BRACKET_PATTERN.matcher(text).replaceAll("");
        Matcher matcher = SPLIT_PATTERN.matcher(cleaned);
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        int start = 0;
        while (matcher.find()) {
            collect(cleaned.substring(start, matcher.start()), seen);
            start = matcher.end();
        }
        collect(cleaned.substring(start), seen);
        for (String tag : seen) {
            if (tags.size() >= maxTags) {
                break;
            }
            tags.add(tag);
        }
        return tags;
    }

    private void collect(String segment, LinkedHashSet<String> seen) {
        if (segment == null) {
            return;
        }
        String value = segment.trim();
        if (StringUtils.hasText(value)) {
            seen.add(value);
        }
    }

    /**
     * 把模型给出的标签词解析为标签扩展 name：先在现有标签库匹配，缺失则新建。
     */
    private Mono<List<String>> resolveTagNames(List<String> tagWords) {
        if (tagWords.isEmpty()) {
            return Mono.just(List.of());
        }
        return client.listAll(Tag.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .map(this::indexByNormalizedName)
            .flatMap(index -> Flux.fromIterable(tagWords)
                .flatMap(word -> resolveOrCreate(word, index))
                .collectList());
    }

    private Map<String, Tag> indexByNormalizedName(List<Tag> tags) {
        Map<String, Tag> index = new HashMap<>();
        for (Tag tag : tags) {
            if (tag.getSpec() == null || tag.getMetadata() == null) {
                continue;
            }
            String displayName = tag.getSpec().getDisplayName();
            String slug = tag.getSpec().getSlug();
            if (StringUtils.hasText(displayName)) {
                index.put(normalize(displayName), tag);
            }
            if (StringUtils.hasText(slug)) {
                index.put(normalize(slug), tag);
            }
        }
        return index;
    }

    private Mono<String> resolveOrCreate(String word, Map<String, Tag> index) {
        String key = normalize(word);
        Tag hit = index.get(key);
        if (hit != null) {
            return Mono.just(hit.getMetadata().getName());
        }
        return createTag(word).map(created -> {
            index.put(key, created);
            return created.getMetadata().getName();
        });
    }

    private Mono<Tag> createTag(String displayName) {
        Tag tag = new Tag();
        Metadata metadata = new Metadata();
        metadata.setName("tag-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        tag.setMetadata(metadata);

        TagSpec spec = new TagSpec();
        spec.setDisplayName(displayName.trim());
        spec.setSlug(slugify(displayName));
        tag.setSpec(spec);

        return client.create(tag);
    }

    /**
     * 保留原有标签，追加新标签并去重，保持先后顺序。
     */
    private List<String> merge(List<String> existingTags, List<String> newTagNames) {
        LinkedHashSet<String> merged = new LinkedHashSet<>(existingTags);
        merged.addAll(nullSafeList(newTagNames));
        return new ArrayList<>(merged);
    }

    private List<String> nullSafeList(List<String> list) {
        return list == null ? List.of() : list;
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String slugify(String value) {
        if (value == null) {
            return "";
        }
        String slug = SLUG_PATTERN.matcher(value.trim().toLowerCase(Locale.ROOT)).replaceAll("-");
        slug = slug.replaceAll("^-+|-+$", "");
        if (!StringUtils.hasText(slug)) {
            slug = "tag-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        }
        return slug;
    }
}
