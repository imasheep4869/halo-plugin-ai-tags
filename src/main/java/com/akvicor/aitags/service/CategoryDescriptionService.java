package com.akvicor.aitags.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.content.Category;
import run.halo.app.core.extension.content.Post;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.aifoundation.chat.GenerateTextResult;
import run.halo.aifoundation.chat.LanguageModel;

import com.akvicor.aitags.setting.TagSettings;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 分类描述补全：依据分类名与该分类下已有文章主题，用 AI 生成一段“收录口径”描述，
 * 回写到分类 description，供后续规则与 AI 归类作为判定依据。
 */
public class CategoryDescriptionService {

    private static final Logger log = LoggerFactory.getLogger(CategoryDescriptionService.class);
    private static final int MAX_DESC_LENGTH = 100;
    private static final int MAX_SAMPLES = 5;
    private static final int MAX_EXCERPT = 40;

    private final ReactiveExtensionClient client;
    private final ExtensionGetter extensionGetter;
    private final TagSettingService settingService;

    public CategoryDescriptionService(ReactiveExtensionClient client,
                                      ExtensionGetter extensionGetter,
                                      TagSettingService settingService) {
        this.client = client;
        this.extensionGetter = extensionGetter;
        this.settingService = settingService;
    }

    /** 补全全部分类描述；force 为 true 时覆盖已有描述。 */
    public Mono<Map<String, Object>> describeAll(boolean force) {
        return client.listAll(Category.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .flatMap(cats -> Flux.fromIterable(cats)
                .concatMap(c -> describeOne(c, force))
                .collectList())
            .map(this::buildReport);
    }

    /** 补全单个分类描述，返回状态明细。 */
    public Mono<Map<String, Object>> describeOne(Category category, boolean force) {
        String name = category.getMetadata().getName();
        String dn = displayName(category);
        String existing = description(category);
        if (StringUtils.hasText(existing) && !force) {
            return Mono.just(detail(dn, "skipped", "已有描述，保持不动", existing));
        }
        return sampleTopics(name)
            .flatMap(topics -> aiGenerateDescription(dn, topics))
            .map(this::cleanDescription)
            .filter(StringUtils::hasText)
            .flatMap(desc -> writeDescription(name, desc).thenReturn(desc))
            .map(desc -> detail(dn, "filled", "已生成分类描述", desc))
            .onErrorResume(e -> {
                log.warn("分类 [{}] 描述生成失败：{}", dn, e.getMessage());
                return Mono.just(detail(dn, "failed", e.getMessage(), existing));
            });
    }

    private Mono<String> aiGenerateDescription(String displayName, List<String> topics) {
        return settingService.getSettings()
            .flatMap(settings -> extensionGetter.getEnabledExtension(AiModelService.class)
                .flatMap(service -> resolveModel(service, settings)
                    .flatMap(model -> ModelRetry.withRetry(model.generateText(buildRequest(displayName, topics, settings))))))
            .map(this::resultText);
    }

    private Mono<List<String>> sampleTopics(String categoryName) {
        return client.listAll(Post.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(post -> !Boolean.TRUE.equals(post.getSpec().getDeleted()))
            .filter(post -> hasCategory(post, categoryName))
            .take(MAX_SAMPLES)
            .map(this::topicOf)
            .collectList();
    }

    private boolean hasCategory(Post post, String categoryName) {
        List<String> categories = post.getSpec().getCategories();
        return categories != null && categories.contains(categoryName);
    }

    private String topicOf(Post post) {
        String title = post.getSpec().getTitle() == null ? "" : post.getSpec().getTitle().trim();
        String excerpt = "";
        if (post.getSpec().getExcerpt() != null && post.getSpec().getExcerpt().getRaw() != null) {
            excerpt = post.getSpec().getExcerpt().getRaw().trim();
        }
        if (excerpt.length() > MAX_EXCERPT) {
            excerpt = excerpt.substring(0, MAX_EXCERPT);
        }
        return StringUtils.hasText(excerpt) ? title + "：" + excerpt : title;
    }

    private Mono<LanguageModel> resolveModel(AiModelService service, TagSettings settings) {
        return StringUtils.hasText(settings.getModelName())
            ? service.languageModel(settings.getModelName())
            : service.languageModel();
    }

    private GenerateTextRequest buildRequest(String displayName, List<String> topics, TagSettings settings) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("分类名称：").append(displayName).append("\n");
        if (topics != null && !topics.isEmpty()) {
            prompt.append("现有文章主题：").append(String.join("；", topics)).append("\n");
        } else {
            prompt.append("现有文章主题：（暂无文章，仅凭分类名判断）\n");
        }
        String system = "你是博客分类规划助手。根据分类名称和该分类下已有文章的主题，用一句中文（40-80字）"
            + "概括这个分类适合收录什么类型的内容。只输出描述本身，不要重复分类名，"
            + "不要引号、编号、括号或额外解释。";
        return GenerateTextRequest.builder()
            .system(system)
            .prompt(prompt.toString())
            .maxOutputTokens(160)
            .temperature(settings.getTemperature())
            .build();
    }

    private String cleanDescription(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replaceAll("[\"“”‘’「」『』]", "").trim();
        text = text.replaceAll("^\\s*\\d+[.、．)]\\s*", "");
        text = text.replaceAll("\\r?\\n", " ").replaceAll("\\s+", " ").trim();
        text = text.replaceAll("[，。；：、\\s]+$", "");
        if (text.length() > MAX_DESC_LENGTH) {
            text = text.substring(0, MAX_DESC_LENGTH);
        }
        return text;
    }

    private Mono<Void> writeDescription(String categoryName, String description) {
        return client.fetch(Category.class, categoryName)
            .flatMap(latest -> {
                latest.getSpec().setDescription(description);
                return client.update(latest).then();
            })
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance));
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

    private Map<String, Object> detail(String displayName, String status, String message, String description) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("displayName", displayName);
        d.put("status", status);
        d.put("message", message);
        d.put("description", description);
        return d;
    }

    private Map<String, Object> buildReport(List<Map<String, Object>> details) {
        int filled = 0, skipped = 0, failed = 0;
        for (Map<String, Object> d : details) {
            switch (String.valueOf(d.get("status"))) {
                case "filled" -> filled++;
                case "skipped" -> skipped++;
                default -> failed++;
            }
        }
        Map<String, Object> report = new HashMap<>();
        report.put("total", details.size());
        report.put("filled", filled);
        report.put("skipped", skipped);
        report.put("failed", failed);
        report.put("details", details);
        return report;
    }

    private static String displayName(Category c) {
        return c.getSpec() == null ? "" : c.getSpec().getDisplayName();
    }

    private static String description(Category c) {
        return c.getSpec() == null ? "" : c.getSpec().getDescription();
    }
}
