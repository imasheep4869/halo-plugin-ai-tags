package com.akvicor.aitags.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.ByteBufMono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;

/**
 * 受控的出站 HTTP 客户端：基于 Reactor Netty 异步非阻塞实现，集中做地址安全校验、
 * 手动重定向跟随（每跳重新校验）、响应大小与超时限制。
 *
 * <p>禁止自动跟随重定向；重定向地址在 {@link AddressGuard} 中再次校验协议与目标地址。
 * DNS 解析等阻塞动作安排在 {@link Schedulers#boundedElastic()}，请求与响应读取保持异步。</p>
 */
public final class SafeHttp {

    private static final Logger log = LoggerFactory.getLogger(SafeHttp.class);

    /** 连接超时。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);

    /** 单次响应读取超时（含重定向每一跳）。 */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(20);

    /** 最多跟随的重定向跳数。 */
    private static final int MAX_REDIRECT_HOPS = 3;

    private static final String USER_AGENT = "halo-plugin-ai-tags/0.6 (+https://github.com/imasheep4869/halo-plugin-ai-tags)";

    private static final HttpClient CLIENT = HttpClient.create()
        .followRedirect(false)
        .responseTimeout(READ_TIMEOUT)
        .headers(headers -> headers.set("User-Agent", USER_AGENT));

    private SafeHttp() {
    }

    /** 抓取文本内容，响应体不超过 maxBytes。 */
    public static Mono<String> fetchText(String url, int maxBytes) {
        return fetchBytes(url, maxBytes)
            .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /** 抓取字节内容，响应体不超过 maxBytes。 */
    public static Mono<byte[]> fetchBytes(String url, int maxBytes) {
        return fetchBytes(url, maxBytes, 0);
    }

    private static Mono<byte[]> fetchBytes(String url, int maxBytes, int hop) {
        return Mono.fromCallable(() -> AddressGuard.assertSafe(url))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(uri -> CLIENT.get()
                .uri(uri.toString())
                .responseSingle((resp, body) -> handle(resp, body, uri, maxBytes, hop)));
    }

    private static Mono<byte[]> handle(HttpClientResponse resp, ByteBufMono body, URI uri,
        int maxBytes, int hop) {
        int status = resp.status().code();
        if (status >= 300 && status < 400) {
            if (hop >= MAX_REDIRECT_HOPS) {
                return Mono.error(new IllegalStateException("重定向次数超过上限 " + MAX_REDIRECT_HOPS));
            }
            String location = resp.responseHeaders().get("Location");
            return Mono.fromCallable(() -> AddressGuard.resolveRedirect(uri, location))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(next -> fetchBytes(next.toString(), maxBytes, hop + 1));
        }
        if (status / 100 != 2) {
            return Mono.error(new IllegalStateException("HTTP " + status));
        }
        long declaredLength = contentLength(resp);
        if (declaredLength > maxBytes) {
            return Mono.error(new IllegalStateException("响应体超出大小限制 " + maxBytes + " 字节"));
        }
        return body.asByteArray()
            .flatMap(bytes -> {
                if (bytes.length > maxBytes) {
                    return Mono.error(new IllegalStateException("响应体超出大小限制 " + maxBytes + " 字节"));
                }
                return Mono.just(bytes);
            })
            .doOnError(e -> log.debug("读取响应失败 [{}]：{}", uri, e.getMessage()));
    }

    private static long contentLength(HttpClientResponse response) {
        Integer length = response.responseHeaders().getInt("content-length");
        return length == null ? -1 : length;
    }
}
