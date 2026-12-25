package com.sujistudy.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.controller.DesktopLifecycleController;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("desktop")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DesktopLifecycleAndSpaTest {

    private static final String IPC_TOKEN = "test-ipc-secret";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void desktopProperties(DynamicPropertyRegistry registry) throws IOException {
        Path dataDir = tempDir.resolve("data");
        Path staticDir = tempDir.resolve("static");
        Files.createDirectories(dataDir);
        Files.createDirectories(staticDir);
        String staticLocation = staticDir.toUri().toString();
        if (!staticLocation.endsWith("/")) {
            staticLocation = staticLocation + "/";
        }
        String staticLocationValue = staticLocation;
        registry.add("SUJISTUDY_DESKTOP_DATA_DIR", () -> dataDir.toString());
        registry.add("SUJISTUDY_DESKTOP_IPC_TOKEN", () -> IPC_TOKEN);
        registry.add("spring.web.resources.static-locations", () -> staticLocationValue);
        registry.add("SUJISTUDY_MAGPIE_BASE_URL", () -> "");
        registry.add("SUJISTUDY_MAGPIE_API_KEY", () -> "");
        registry.add("SUJISTUDY_MAGPIE_CHAT_MODEL", () -> "");
        registry.add("SUJISTUDY_EMBEDDING_MODEL", () -> "");
        registry.add("SUJISTUDY_RAG_ENABLED", () -> "true");
    }

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void writeStaticAssets() throws IOException {
        Path staticDir = tempDir.resolve("static");
        Files.createDirectories(staticDir.resolve("assets"));
        Files.writeString(staticDir.resolve("index.html"),
                "<!doctype html><html><body><div id=\"root\">SujiStudy SPA</div></body></html>");
        Files.writeString(staticDir.resolve("assets/app.js"), "window.__app = 'ready';");
    }

    @Test
    void shutdownEndpointRejectsBlankOrMismatchedTokenWith403() throws Exception {
        for (String configured : new String[]{null, "", "   "}) {
            AtomicInteger exits = new AtomicInteger(-1);
            DesktopLifecycleController controller = lifecycleController(configured, code -> exits.set(code));

            ResponseEntity<Map<String, String>> response = controller.shutdown(configured);

            assertEquals(403, response.getStatusCode().value());
            assertEquals("DESKTOP_SHUTDOWN_FORBIDDEN", response.getBody().get("code"));
            assertEquals("未授权触发桌面端关停", response.getBody().get("error"));
            assertEquals(-1, exits.get());
        }

        AtomicInteger exits = new AtomicInteger(-1);
        DesktopLifecycleController controller = lifecycleController(IPC_TOKEN, code -> exits.set(code));

        assertEquals(403, controller.shutdown(null).getStatusCode().value());
        assertEquals(403, controller.shutdown("wrong-token").getStatusCode().value());
        assertEquals(-1, exits.get());
    }

    @Test
    void shutdownEndpointStartsDaemonThreadAndExitsWithZeroWhenTokenMatches() throws Exception {
        CountDownLatch exited = new CountDownLatch(1);
        AtomicInteger exitCode = new AtomicInteger(-1);
        AtomicReference<String> threadName = new AtomicReference<>();
        AtomicBoolean daemon = new AtomicBoolean(false);
        DesktopLifecycleController controller = lifecycleController(IPC_TOKEN, code -> {
            threadName.set(Thread.currentThread().getName());
            daemon.set(Thread.currentThread().isDaemon());
            exitCode.set(code);
            exited.countDown();
        });

        ResponseEntity<Map<String, String>> response = controller.shutdown(IPC_TOKEN);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("shutting_down", response.getBody().get("status"));
        assertTrue(exited.await(3, TimeUnit.SECONDS));
        assertEquals(0, exitCode.get());
        assertEquals("desktop-shutdown", threadName.get());
        assertTrue(daemon.get());
    }

    @Test
    void ipcTokenGatesDesktopApiButPublicStatusSucceedsWithValidToken() throws Exception {
        HttpResponse<String> unauthorized = send(HttpRequest.newBuilder(uri("/api/desktop/status"))
                .GET()
                .build());
        assertEquals(401, unauthorized.statusCode());
        assertTrue(unauthorized.body().contains("DESKTOP_IPC_UNAUTHORIZED"), unauthorized.body());

        HttpResponse<String> authorized = send(HttpRequest.newBuilder(uri("/api/desktop/status"))
                .header("X-Desktop-Token", IPC_TOKEN)
                .GET()
                .build());
        assertEquals(200, authorized.statusCode());
        assertTrue(authorized.body().contains("\"desktop\""), authorized.body());
    }

    @Test
    void servesIndexForRootAndClientRoutesAndServesExistingAssets() throws Exception {
        HttpResponse<String> root = send(HttpRequest.newBuilder(uri("/"))
                .GET()
                .build());
        assertEquals(200, root.statusCode());
        assertTrue(root.body().contains("SujiStudy SPA"), root.body());

        HttpResponse<String> clientRoute = send(HttpRequest.newBuilder(uri("/workspace/notes"))
                .GET()
                .build());
        assertEquals(200, clientRoute.statusCode());
        assertTrue(clientRoute.body().contains("SujiStudy SPA"), clientRoute.body());

        HttpResponse<String> asset = send(HttpRequest.newBuilder(uri("/assets/app.js"))
                .GET()
                .build());
        assertEquals(200, asset.statusCode());
        assertTrue(asset.body().contains("window.__app"), asset.body());

        HttpResponse<String> missing = send(HttpRequest.newBuilder(uri("/assets/missing.js"))
                .GET()
                .build());
        assertEquals(404, missing.statusCode());
    }

    @Test
    void unknownApiRouteReturns404InsteadOfSpaFallback() throws Exception {
        String sessionToken = desktopSessionToken();

        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/unknown-endpoint"))
                .header("X-Desktop-Token", IPC_TOKEN)
                .header("Authorization", "Bearer " + sessionToken)
                .GET()
                .build());
        assertEquals(404, response.statusCode());
        assertFalse(response.body().contains("SujiStudy SPA"), response.body());
    }

    private String desktopSessionToken() throws Exception {
        HttpResponse<String> session = send(HttpRequest.newBuilder(uri("/api/desktop/session"))
                .header("X-Desktop-Token", IPC_TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
        assertEquals(200, session.statusCode(), session.body());
        JsonNode body = new ObjectMapper().readTree(session.body());
        return body.path("token").asText();
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static DesktopLifecycleController lifecycleController(String token, IntConsumer exitHandler)
            throws Exception {
        Constructor<DesktopLifecycleController> constructor = DesktopLifecycleController.class
                .getDeclaredConstructor(String.class, IntConsumer.class);
        constructor.setAccessible(true);
        return constructor.newInstance(token, exitHandler);
    }
}
