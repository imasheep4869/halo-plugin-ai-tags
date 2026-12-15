package com.akvicor.aitags.service;

import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Mono;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.aifoundation.chat.GenerateTextResult;
import run.halo.aifoundation.chat.LanguageModel;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.security.TaskRegistry;
import com.akvicor.aitags.setting.TagSettings;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 文章发布后，仅在尚未填写手写摘要时，调用语言模型生成一段简短简介，
 * 回写到文章 excerpt.raw；已有摘要保持不变，不覆盖人工内容。
 */
@Component
public class SummaryGenerationService extends PostFieldGeneration {

    private static final int MAX_BODY_LENGTH = 1000;
    private static final int DEFAULT_MAX_LENGTH = 100;
    private static final int MIN_MAX_LENGTH = 40;
    private static final int MAX_MAX_LENGTH = 200;

    private static final String SYSTEM_PROMPT = """
        你是博客文章简介撰写助手。根据文章标题与正文，写一段简短中文简介，概括文章主题与核心要点。要求：
        1. 一两句话，控制在 {max} 字以内；
        2. 只输出简介正文本身，不要标题、不要列表、不要分点、不要序号；
        3. 不要包裹引号，不要重复文章标题，不要输出 JSON 或代码块。""";

    private final ExtensionGetter extensionGetter;

    public SummaryGenerationService(ReactiveExtensionClient client,
                                   PostContentService postContentService,
                                   ExtensionGetter extensionGetter,
                                   TagSettingService settingService,
                                   TaskRegistry taskRegistry) {
        super("简介", client, postContentService, settingService, taskRegistry);
        this.extensionGetter = extensionGetter;
    }

    @Override
    public boolean missing(Post.PostSpec spec) {
        return spec.getExcerpt() == null || !StringUtils.hasText(spec.getExcerpt().getRaw());
    }

    @Override
    protected Mono<Map<String, Object>> generate(Release release, Post post,
        ContentWrapper wrapper, TagSettings settings) {
        if (!Boolean.TRUE.equals(settings.getSummaryEnabled())) {
            return Mono.just(skip("简介生成未开启"));
        }

        String title = post.getSpec().getTitle();
        String body = extractBody(wrapper);
        if (!StringUtils.hasText(title) && !StringUtils.hasText(body)) {
            return Mono.just(skip("无标题与正文"));
        }

        int maxLength = resolveMaxLength(settings);
        return resolveModel(settings)
            .flatMap(model -> model.generateText(buildRequest(title, body, settings, maxLength)))
            .map(this::resultText)
            .map(text -> cleanSummary(text, maxLength))
            .filter(StringUtils::hasText)
            .switchIfEmpty(Mono.error(new IllegalStateException("模型未返回有效简介")))
            .flatMap(summary -> write(release, spec -> {
                Post.Excerpt excerpt = new Post.Excerpt();
                excerpt.setRaw(summary);
                excerpt.setAutoGenerate(false);
                spec.setExcerpt(excerpt);
            }, filled()));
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

    private int resolveMaxLength(TagSettings settings) {
        Integer value = settings.getSummaryMaxLength();
        if (value == null) {
            return DEFAULT_MAX_LENGTH;
        }
        return Math.min(MAX_MAX_LENGTH, Math.max(MIN_MAX_LENGTH, value));
    }

    private int resolveMaxTokens(int maxLength) {
        return Math.min(256, Math.max(120, maxLength * 2));
    }

    private GenerateTextRequest buildRequest(String title, String body, TagSettings settings, int maxLength) {
        StringBuilder prompt = new StringBuilder();
        if (StringUtils.hasText(title)) {
            prompt.append("文章标题：").append(title.trim()).append("\n\n");
        }
        prompt.append("正文：").append(body == null ? "" : body.trim());
        String systemPrompt = SYSTEM_PROMPT.replace("{max}", String.valueOf(maxLength));
        return GenerateTextRequest.builder()
            .system(systemPrompt)
            .maxRetries(0)
            .prompt(prompt.toString())
            .maxOutputTokens(resolveMaxTokens(maxLength))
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

    private String cleanSummary(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String value = text.trim().replaceAll("\\s+", " ");
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '“' && last == '”') || (first == '"' && last == '"')
                || (first == '‘' && last == '’') || (first == '\'' && last == '\'')) {
                value = value.substring(1, value.length() - 1).trim();
            }
        }
        if (value.length() > maxLength) {
            value = value.substring(0, maxLength);
        }
        return value;
    }
}
