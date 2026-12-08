package com.akvicor.aitags.service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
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
public class SummaryGenerationService {

    private static final Logger log = LoggerFactory.getLogger(SummaryGenerationService.class);

    private static final int MAX_BODY_LENGTH = 1000;
    private static final int DEFAULT_MAX_LENGTH = 100;
    private static final int MIN_MAX_LENGTH = 40;
    private static final int MAX_MAX_LENGTH = 200;

    private static final String SYSTEM_PROMPT = """
        你是博客文章简介撰写助手。根据文章标题与正文，写一段简短中文简介，概括文章主题与核心要点。要求：
        1. 一两句话，控制在 {max} 字以内；
        2. 只输出简介正文本身，不要标题、不要列表、不要分点、不要序号；
        3. 不要包裹引号，不要重复文章标题，不要输出 JSON 或代码块。""";

    private final ReactiveExtensionClient client;
    private final PostContentService postContentService;
    private final ExtensionGetter extensionGetter;
    private final TagSettingService settingService;
    private final TaskRegistry taskRegistry;

    public SummaryGenerationService(ReactiveExtensionClient client,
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
            ok -> log.info("文章 [{}] AI 简介处理完成：{}", postName, ok.get("status")),
            err -> log.error("文章 [{}] AI 简介生成失败", postName, err)
        );
    }

    /**
     * 手动补齐单篇简介，返回补齐状态与原因：filled / skipped / failed。
     * 供后台批量报告端点复用。
     */
    public Mono<Map<String, Object>> backfillOne(String postName) {
        return Mono.zip(
                client.fetch(Post.class, postName),
                loadContent(postName),
                settingService.getSettings()
            )
            .flatMap(tuple -> evaluate(tuple.getT1(), tuple.getT2(), tuple.getT3()))
            .onErrorResume(e -> {
                log.warn("文章 [{}] 简介补齐失败：{}", postName, e.getMessage());
                return Mono.just(fail(e.getMessage()));
            });
    }

    private Mono<Map<String, Object>> evaluate(Post post, ContentWrapper wrapper, TagSettings settings) {
        if (post == null || post.getSpec() == null || Boolean.TRUE.equals(post.getSpec().getDeleted())) {
            return Mono.just(skip("文章不存在或已删除"));
        }
        if (!Boolean.TRUE.equals(settings.getSummaryEnabled())) {
            return Mono.just(skip("简介生成未开启"));
        }

        String existingRaw = rawSummary(post);
        if (StringUtils.hasText(existingRaw)) {
            return Mono.just(skip("已有简介，保持不动"));
        }

        String title = post.getSpec().getTitle();
        String body = extractBody(wrapper);
        if (!StringUtils.hasText(title) && !StringUtils.hasText(body)) {
            return Mono.just(skip("无标题与正文"));
        }

        int maxLength = resolveMaxLength(settings);
        String postName = post.getMetadata().getName();
        return resolveModel(settings)
            .flatMap(model -> ModelRetry.withRetry(model.generateText(buildRequest(title, body, settings, maxLength))))
            .map(this::resultText)
            .map(text -> cleanSummary(text, maxLength))
            .filter(StringUtils::hasText)
            .switchIfEmpty(Mono.error(new IllegalStateException("模型未返回有效简介")))
            .flatMap(summary -> writeSummary(postName, summary))
            .then(Mono.just(filled("已生成简介")));
    }

    private Map<String, Object> status(String status, String message) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("status", status);
        d.put("message", message);
        return d;
    }

    private Map<String, Object> skip(String message) {
        return status("skipped", message);
    }

    private Map<String, Object> filled(String message) {
        return status("filled", message);
    }

    private Map<String, Object> fail(String message) {
        return status("failed", message);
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

    private String rawSummary(Post post) {
        Post.Excerpt excerpt = post.getSpec().getExcerpt();
        return excerpt == null ? null : excerpt.getRaw();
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

    /**
     * 回写前重新拉取最新文章，避免并发更新导致乐观锁冲突；冲突后退避重试一次。
     */
    private Mono<Void> writeSummary(String postName, String summary) {
        return client.fetch(Post.class, postName)
            .flatMap(latest -> {
                Post.Excerpt excerpt = latest.getSpec().getExcerpt();
                if (excerpt == null) {
                    excerpt = new Post.Excerpt();
                    latest.getSpec().setExcerpt(excerpt);
                }
                excerpt.setRaw(summary);
                excerpt.setAutoGenerate(Boolean.FALSE);
                return client.update(latest);
            })
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance))
            .then();
    }
}
