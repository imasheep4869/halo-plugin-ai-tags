package com.akvicor.aitags.security;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import io.netty.channel.ChannelOption;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.resolver.SimpleNameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;

/**
 * 受控的出站 HTTP 客户端：基于 Reactor Netty 异步非阻塞实现，集中做地址安全校验、
 * 解析结果固定（防 DNS 重绑定）、手动重定向跟随（每跳重新校验）、流式大小上限与超时限制。
 *
 * <p>禁止自动跟随重定向；重定向地址在 {@link AddressGuard} 中再次校验并固定 IP。
 * 响应体采用流式分块累计读取，超过 {@code maxBytes} 时立即中止连接，不先把整包读入内存。</p>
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

    private static final HttpClient BASE_CLIENT = HttpClient.create()
        .followRedirect(false)
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) CONNECT_TIMEOUT.toMillis())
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
        return Mono.fromCallable(() -> AddressGuard.assertSafeAndResolve(url))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(target -> fetchBytes(target, maxBytes, 0));
    }

    static Mono<byte[]> fetchBytes(AddressGuard.ResolvedTarget target, int maxBytes) {
        return fetchBytes(target, maxBytes, 0);
    }

    private static Mono<byte[]> fetchBytes(AddressGuard.ResolvedTarget target, int maxBytes, int hop) {
        URI uri = target.uri();
        return BASE_CLIENT
            .resolver(pinnedResolver(uri.getHost(), target.addresses()))
            .get()
            .uri(uri.toString())
            .response((resp, bodyFlux) -> handle(resp, bodyFlux, uri, maxBytes, hop))
            .next()
            .doOnError(e -> log.debug("读取响应失败 [{}]：{}", uri, e.getMessage()));
    }

    private static Mono<byte[]> handle(HttpClientResponse resp, ByteBufFlux bodyFlux, URI uri,
        int maxBytes, int hop) {
        int status = resp.status().code();
        if (status >= 300 && status < 400) {
            if (hop >= MAX_REDIRECT_HOPS) {
                return Mono.error(new IllegalStateException("重定向次数超过上限 " + MAX_REDIRECT_HOPS));
            }
            String location = resp.responseHeaders().get("Location");
            return Mono.fromCallable(() -> AddressGuard.resolveRedirectTarget(uri, location))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(next -> fetchBytes(next, maxBytes, hop + 1));
        }
        if (status / 100 != 2) {
            return Mono.error(new IllegalStateException("HTTP " + status));
        }
        long declaredLength = contentLength(resp);
        if (declaredLength > maxBytes) {
            return Mono.error(new IllegalStateException("响应体超出大小限制 " + maxBytes + " 字节"));
        }
        return readBounded(bodyFlux, maxBytes);
    }

    /** 流式累计读取响应分块；任意时刻累计字节超过 maxBytes 立即抛出异常中止上游流。 */
    private static Mono<byte[]> readBounded(ByteBufFlux bodyFlux, int maxBytes) {
        return Mono.defer(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return bodyFlux
                .doOnNext(buf -> {
                    int readable = buf.readableBytes();
                    if (readable <= 0) {
                        return;
                    }
                    if ((long) out.size() + readable > maxBytes) {
                        throw new IllegalStateException("响应体超出大小限制 " + maxBytes + " 字节");
                    }
                    byte[] chunk = new byte[readable];
                    buf.readBytes(chunk);
                    out.write(chunk, 0, readable);
                })
                .then(Mono.fromSupplier(out::toByteArray));
        });
    }

    private static long contentLength(HttpClientResponse response) {
        String raw = response.responseHeaders().get("content-length");
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 固定已校验的解析地址，阻止 Netty 在连接阶段重新发起 DNS 解析（消除 DNS 重绑定窗口）。
     */
    private static AddressResolverGroup<InetSocketAddress> pinnedResolver(String expectedHost,
        List<InetAddress> addresses) {
        return new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return new InetSocketAddressResolver(executor, new SimpleNameResolver<>(executor) {
                    @Override
                    protected void doResolve(String inetHost, Promise<InetAddress> promise) {
                        if (expectedHost == null || !expectedHost.equalsIgnoreCase(inetHost) || addresses.isEmpty()) {
                            promise.setFailure(new UnknownHostException("拒绝未固定解析的主机：" + inetHost));
                            return;
                        }
                        promise.setSuccess(addresses.get(0));
                    }

                    @Override
                    protected void doResolveAll(String inetHost, Promise<List<InetAddress>> promise) {
                        if (expectedHost == null || !expectedHost.equalsIgnoreCase(inetHost) || addresses.isEmpty()) {
                            promise.setFailure(new UnknownHostException("拒绝未固定解析的主机：" + inetHost));
                            return;
                        }
                        promise.setSuccess(addresses);
                    }
                });
            }
        };
    }
}
