package com.akvicor.aitags.service;

import java.io.IOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.springframework.web.reactive.function.client.WebClientResponseException;

import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * 模型调用的瞬时错误退避重试。
 *
 * <p>仅对限流（429）与服务端 5xx，以及网络 / IO / 超时类瞬时错误做有限次指数退避；
 * 业务校验、模型空结果等不可重试错误直接抛出，不做重试。乐观锁冲突的重试仍由各
 * 服务回写步骤自行处理，与此处模型调用重试互不影响。</p>
 */
public final class ModelRetry {

    /** 额外重试次数：首次尝试 + 2 次退避重试。 */
    private static final int MAX_ATTEMPTS = 2;

    /** 首次退避等待，之后按指数倍增。 */
    private static final Duration MIN_BACKOFF = Duration.ofMillis(600);

    private ModelRetry() {
    }

    /**
     * 对模型调用 Mono 套上瞬时错误退避重试。
     *
     * @param source 模型调用链路
     * @param <T>    模型结果类型
     * @return 套好重试的链路
     */
    public static <T> Mono<T> withRetry(Mono<T> source) {
        return source.retryWhen(Retry.backoff(MAX_ATTEMPTS, MIN_BACKOFF)
            .filter(ModelRetry::isRetryable));
    }

    private static boolean isRetryable(Throwable err) {
        Throwable cause = err;
        while (cause != null) {
            if (cause instanceof WebClientResponseException webEx) {
                int code = webEx.getStatusCode().value();
                return code == 429 || code >= 500;
            }
            if (cause instanceof IOException || cause instanceof TimeoutException) {
                return true;
            }
            Integer statusCode = extractStatusCode(cause);
            if (statusCode != null) {
                return statusCode == 429 || statusCode >= 500;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 兼容 ai-foundation 内部传输异常（如 ProviderHttpException）的状态码读取，
     * 避免编译期耦合插件内部实现类。
     */
    private static Integer extractStatusCode(Throwable cause) {
        if (!cause.getClass().getName().endsWith("ProviderHttpException")) {
            return null;
        }
        try {
            Method m = cause.getClass().getMethod("getStatusCode");
            Object val = m.invoke(cause);
            if (val instanceof Number num) {
                return num.intValue();
            }
        } catch (ReflectiveOperationException ignored) {
            // 忽略反射异常，按不可重试处理
        }
        return null;
    }
}
