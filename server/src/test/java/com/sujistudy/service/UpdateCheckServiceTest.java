package com.sujistudy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class UpdateCheckServiceTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startMockServer(AtomicInteger hits, AtomicInteger statusCode, AtomicReference<String> body)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repos/meowmeowloong/sujistudyAi/releases/latest", (HttpExchange exchange) -> {
            hits.incrementAndGet();
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void detectsNewerReleaseAndExtractsInstallerAndPortableAssets() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> body = new AtomicReference<>("""
                {
                  "tag_name": "v1.0.20",
                  "html_url": "https://github.com/meowmeowloong/sujistudyAi/releases/tag/v1.0.20",
                  "published_at": "2026-12-26T00:00:00Z",
                  "body": "新增更新检测功能",
                  "assets": [
                    {
                      "name": "SujiStudyAI-1.0.20-win.zip",
                      "browser_download_url": "https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/SujiStudyAI-1.0.20-win.zip"
                    },
                    {
                      "name": "SujiStudyAI-Setup-1.0.20.exe",
                      "browser_download_url": "https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/SujiStudyAI-Setup-1.0.20.exe"
                    },
                    {
                      "name": "unsafe.exe",
                      "browser_download_url": "javascript:alert(1)"
                    }
                  ]
                }
                """);
        String baseUrl = startMockServer(hits, status, body);
        var service = new UpdateCheckService(
                "1.0.19", "meowmeowloong/sujistudyAi", true, baseUrl,
                new ObjectMapper(), HttpClient.newHttpClient(),
                Clock.fixed(Instant.parse("2026-12-26T01:00:00Z"), ZoneOffset.UTC));

        var result = service.check(false);
        assertEquals("UPDATE_AVAILABLE", result.status());
        assertTrue(result.hasUpdate());
        assertEquals("1.0.19", result.currentVersion());
        assertEquals("1.0.20", result.latestVersion());
        assertEquals("https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/SujiStudyAI-Setup-1.0.20.exe",
                result.installerUrl());
        assertEquals("https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/SujiStudyAI-1.0.20-win.zip",
                result.portableUrl());
        assertEquals("新增更新检测功能", result.releaseNotes());
        assertEquals(1, hits.get());
    }

    @Test
    void reportsUpToDateAndHonorsCacheAndForceCooldown() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> body = new AtomicReference<>("""
                {
                  "tag_name": "v1.0.19",
                  "html_url": "https://github.com/meowmeowloong/sujistudyAi/releases/tag/v1.0.19",
                  "assets": []
                }
                """);
        String baseUrl = startMockServer(hits, status, body);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T01:00:00Z"));
        var service = new UpdateCheckService(
                "1.0.19", "meowmeowloong/sujistudyAi", true, baseUrl,
                new ObjectMapper(), HttpClient.newHttpClient(), clock);

        var first = service.check(false);
        assertEquals("UP_TO_DATE", first.status());
        assertFalse(first.hasUpdate());
        assertEquals(1, hits.get());

        clock.advance(Duration.ofMinutes(5));
        service.check(false);
        assertEquals(1, hits.get(), "30 分钟缓存期内不重复请求");

        service.check(true);
        assertEquals(2, hits.get(), "超过 15 秒冷却后强制刷新会请求更新源");

        service.check(true);
        assertEquals(2, hits.get(), "15 秒冷却期内不重复强制请求");
    }

    @Test
    void degradesGracefullyOnRateLimitAndDisabledConfig() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(429);
        AtomicReference<String> body = new AtomicReference<>("{}");
        String baseUrl = startMockServer(hits, status, body);

        var limited = new UpdateCheckService(
                "1.0.19", "meowmeowloong/sujistudyAi", true, baseUrl,
                new ObjectMapper(), HttpClient.newHttpClient(),
                Clock.fixed(Instant.parse("2026-12-26T01:00:00Z"), ZoneOffset.UTC));
        var result = limited.check(false);
        assertEquals("UNAVAILABLE", result.status());
        assertFalse(result.hasUpdate());
        assertNotNull(result.message());

        var disabled = new UpdateCheckService(
                "1.0.19", "meowmeowloong/sujistudyAi", false, baseUrl,
                new ObjectMapper(), HttpClient.newHttpClient(), Clock.systemUTC());
        var disabledResult = disabled.check(true);
        assertEquals("DISABLED", disabledResult.status());
        assertFalse(disabledResult.hasUpdate());
        assertEquals(1, hits.get());
    }

    @Test
    void comparesSemverVersionsCorrectly() {
        assertTrue(UpdateCheckService.compareVersions("1.0.20", "1.0.19") > 0);
        assertTrue(UpdateCheckService.compareVersions("v1.1.0", "1.0.99") > 0);
        assertTrue(UpdateCheckService.compareVersions("1.0.19", "1.0.19-beta.1") > 0);
        assertEquals(0, UpdateCheckService.compareVersions("v1.0.19", "1.0.19"));
        assertTrue(UpdateCheckService.compareVersions("1.0.18", "1.0.19") < 0);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration duration) {
            this.current = this.current.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
