package com.akvicor.aitags.security;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafeHttpTest {

    @Test
    void abortsChunkedResponseExceedingMaxBytesWithoutContentLength() throws Exception {
        byte[] chunk = "A".repeat(1024).getBytes(StandardCharsets.UTF_8);
        DisposableServer server = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .route(routes -> routes
                .get("/oversize", (req, res) -> res.send(
                    Flux.range(0, 10).map(i -> Unpooled.wrappedBuffer(chunk))))
                .get("/ok", (req, res) -> res.send(
                    Flux.range(0, 2).map(i -> Unpooled.wrappedBuffer(chunk)))))
            .bindNow();

        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            AddressGuard.ResolvedTarget oversizeTarget = new AddressGuard.ResolvedTarget(
                URI.create("http://127.0.0.1:" + server.port() + "/oversize"),
                List.of(loopback));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> SafeHttp.fetchBytes(oversizeTarget, 2500).block());
            assertTrue(ex.getMessage().contains("超出大小限制"));

            AddressGuard.ResolvedTarget okTarget = new AddressGuard.ResolvedTarget(
                URI.create("http://127.0.0.1:" + server.port() + "/ok"),
                List.of(loopback));
            byte[] body = SafeHttp.fetchBytes(okTarget, 2500).block();
            assertEquals(2048, body.length);
        } finally {
            server.disposeNow();
        }
    }
}
