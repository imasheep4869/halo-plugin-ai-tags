package com.akvicor.aitags.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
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
 * 仅为没有标签的已发布文章提炼标签，标签库中不存在的标签自动创建。
 */
@Component
public class TagGenerationService extends PostFieldGeneration {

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

    private final ExtensionGetter extensionGetter;

    public TagGenerationService(ReactiveExtensionClient client,
                                PostContentService postContentService,
                                ExtensionGetter extensionGetter,
                                TagSettingService settingService,
                                TaskRegistry taskRegistry) {
        super("标签", client, postContentService, settingService, taskRegistry);
        this.extensionGetter = extensionGetter;
    }

    @Override
    public boolean missing(Post.PostSpec spec) {
        return spec.getTags() == null || spec.getTags().isEmpty();
    }

    @Override
    protected Mono<Map<String, Object>> generate(Release release, Post post,
        ContentWrapper wrapper, TagSettings settings) {
        String title = post.getSpec().getTitle();
        String body = extractBody(wrapper);
        if (!StringUtils.hasText(title) && !StringUtils.hasText(body)) {
            return Mono.just(skip("无标题与正文"));
        }

        return resolveModel(settings)
            .flatMap(model -> model.generateText(buildRequest(title, body, settings)))
            .map(this::resultText)
            .map(text -> parseTags(text, settings.getMaxTags()))
            .filter(words -> !words.isEmpty())
            .switchIfEmpty(Mono.error(new IllegalStateException("模型未返回有效标签")))
            .flatMap(words -> fetchMissing(release).flatMap(latest -> resolveTagNames(words)))
            .filter(names -> !names.isEmpty())
            .flatMap(names -> write(release, spec -> spec.setTags(names),
                Map.of("status", "tagged", "message", "已补充标签", "tags", names)));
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
            .maxRetries(0)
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
                .concatMap(word -> resolveOrCreate(word, index))
                .distinct()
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
