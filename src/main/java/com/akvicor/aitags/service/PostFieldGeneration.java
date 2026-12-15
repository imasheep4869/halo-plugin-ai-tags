package com.akvicor.aitags.service;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.extension.ReactiveExtensionClient;

import com.akvicor.aitags.security.TaskRegistry;
import com.akvicor.aitags.setting.TagSettingService;
import com.akvicor.aitags.setting.TagSettings;

/** 每个字段一个单例服务。发布、单篇和批量补齐共用同一组在途任务。 */
public abstract class PostFieldGeneration {

    private final Logger log = LoggerFactory.getLogger(getClass());

    protected record Release(String name, String snapshot) {
    }

    protected final ReactiveExtensionClient client;
    private final PostContentService contents;
    private final TagSettingService settings;
    private final TaskRegistry tasks;
    private final String field;
    private final Set<Release> running = ConcurrentHashMap.newKeySet();
    // 资源版本会因回写改变，以发布快照识别重复事件，包括失败后延迟到达的事件。
    private final Cache<Release, Boolean> published = Caffeine.newBuilder()
        .maximumSize(4096).build();

    protected PostFieldGeneration(String field, ReactiveExtensionClient client,
        PostContentService contents, TagSettingService settings, TaskRegistry tasks) {
        this.field = field;
        this.client = client;
        this.contents = contents;
        this.settings = settings;
        this.tasks = tasks;
    }

    public static boolean isPublished(Post post) {
        return post != null && post.getMetadata() != null && post.getSpec() != null
            && !post.isDeleted() && !Boolean.FALSE.equals(post.getSpec().getPublish())
            && post.isPublished() && StringUtils.hasText(post.getSpec().getReleaseSnapshot());
    }

    public abstract boolean missing(Post.PostSpec spec);

    protected abstract Mono<Map<String, Object>> generate(Release release, Post post,
        ContentWrapper content, TagSettings settings);

    public void onPublished(String name) {
        dispatch(run(name, true), name);
    }

    /** 用户主动重试时只检查在途任务和最新字段，不受历史发布事件影响。 */
    public void dispatchBackfill(String name) {
        dispatch(backfillOne(name), name);
    }

    private void dispatch(Mono<Map<String, Object>> task, String name) {
        tasks.subscribe(task,
            result -> log.debug("文章 [{}] {}处理结果：{}", name, field, result.get("status")),
            error -> log.error("文章 [{}] {}处理失败", name, field, error));
    }

    public Mono<Map<String, Object>> backfillOne(String name) {
        return run(name, false);
    }

    private Mono<Map<String, Object>> run(String name, boolean automatic) {
        return Mono.defer(() -> client.fetch(Post.class, name))
            .filter(PostFieldGeneration::isPublished)
            .flatMap(post -> {
                Release release = new Release(name, post.getSpec().getReleaseSnapshot());
                if (automatic && published.asMap().putIfAbsent(release, true) != null) {
                    return Mono.just(skip("本次发布已处理"));
                }
                if (!missing(post.getSpec())) {
                    return Mono.just(skip("已有" + field + "，保持不动"));
                }
                if (!running.add(release)) {
                    return Mono.just(skip(field + "正在生成中"));
                }
                return Mono.defer(() -> Mono.zip(
                        contents.getSpecifiedContent(name, release.snapshot()), settings.getSettings()))
                    .switchIfEmpty(Mono.error(new IllegalStateException("未读取到发布正文或配置")))
                    .flatMap(data -> fetchMissing(release)
                        .flatMap(latest -> generate(release, latest, data.getT1(), data.getT2())))
                    .defaultIfEmpty(skip("发布状态已变化或已有" + field))
                    .doFinally(signal -> running.remove(release));
            })
            .defaultIfEmpty(skip("文章不存在、已删除或未发布"))
            .onErrorResume(error -> {
                log.warn("文章 [{}] {}补齐失败：{}", name, field, error.getMessage());
                String message = error.getMessage();
                return Mono.just(Map.of("status", "failed",
                    "message", StringUtils.hasText(message) ? message : field + "生成失败"));
            });
    }

    /** 调用模型、创建附件或标签、回写前均检查当前发布快照和目标字段。 */
    protected Mono<Post> fetchMissing(Release release) {
        return Mono.defer(() -> client.fetch(Post.class, release.name()))
            .filter(PostFieldGeneration::isPublished)
            .filter(post -> release.snapshot().equals(post.getSpec().getReleaseSnapshot()))
            .filter(post -> missing(post.getSpec()));
    }

    /** 只有读改写参与乐观锁重试，不重复请求模型、创建标签或上传附件。 */
    protected Mono<Map<String, Object>> write(Release release, Consumer<Post.PostSpec> mutation,
        Map<String, Object> success) {
        return fetchMissing(release)
            .flatMap(latest -> {
                mutation.accept(latest.getSpec());
                return client.update(latest);
            })
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance))
            .map(updated -> success);
    }

    protected Map<String, Object> skip(String message) {
        return Map.of("status", "skipped", "message", message);
    }

    protected Map<String, Object> filled() {
        return Map.of("status", "filled", "message", "已生成" + field);
    }
}
