package com.akvicor.aitags.security;

import java.util.function.Consumer;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.Disposable.Composite;
import reactor.core.publisher.Mono;

/**
 * 后台异步任务订阅注册表。
 *
 * <p>插件触发的标签 / 封面 / 简介补齐、批量补齐等异步链路都在此登记；
 * 插件禁用、卸载或上下文关闭时统一取消所有尚未完成的订阅，停止后不再写入文章。</p>
 */
@Component
public class TaskRegistry {

    private static final Logger log = LoggerFactory.getLogger(TaskRegistry.class);

    private final Composite disposables = Disposables.composite();

    /** 登记一个已订阅的任务订阅，返回原始 Disposable 便于单独取消。 */
    public Disposable register(Disposable disposable) {
        if (disposable != null) {
            disposables.add(disposable);
        }
        return disposable;
    }

    /** 订阅并登记一个 Mono 链路。 */
    public <T> Disposable subscribe(Mono<T> source, Consumer<? super T> onNext,
        Consumer<? super Throwable> onError) {
        // 先登记后订阅，避免同步完成的任务长期留在注册表里。
        Disposable.Swap handle = Disposables.swap();
        if (disposables.add(handle)) {
            handle.update(source.doFinally(signal -> disposables.remove(handle))
                .subscribe(onNext, onError));
        }
        return handle;
    }

    /** 插件生命周期结束：取消全部在途任务。 */
    @PreDestroy
    public void shutdown() {
        if (!disposables.isDisposed()) {
            log.info("取消插件全部在途异步任务，待取消订阅数：{}", disposables.size());
            disposables.dispose();
        }
    }
}
