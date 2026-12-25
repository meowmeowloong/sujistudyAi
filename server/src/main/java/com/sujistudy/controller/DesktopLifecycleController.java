package com.sujistudy.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntConsumer;

@RestController
@Profile("desktop")
@RequestMapping("/api/desktop")
public class DesktopLifecycleController {

    private static final String TOKEN_HEADER = "X-Desktop-Token";
    private static final long RESPONSE_FLUSH_DELAY_MS = 80L;

    private final String ipcToken;
    private final IntConsumer exitHandler;

    @Autowired
    public DesktopLifecycleController(ConfigurableApplicationContext context,
                                      @Value("${SUJISTUDY_DESKTOP_IPC_TOKEN:}") String ipcToken) {
        this(ipcToken, code -> {
            SpringApplication.exit(context, () -> code);
            System.exit(code);
        });
    }

    DesktopLifecycleController(String ipcToken, IntConsumer exitHandler) {
        this.ipcToken = ipcToken;
        this.exitHandler = exitHandler;
    }

    @PostMapping("/shutdown")
    public ResponseEntity<Map<String, String>> shutdown(
            @RequestHeader(value = TOKEN_HEADER, required = false) String actualToken) {
        if (ipcToken == null || ipcToken.isBlank() || !matches(actualToken)) {
            Map<String, String> body = new LinkedHashMap<>();
            body.put("error", "未授权触发桌面端关停");
            body.put("code", "DESKTOP_SHUTDOWN_FORBIDDEN");
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        }
        Thread shutdownThread = new Thread(() -> {
            try {
                Thread.sleep(RESPONSE_FLUSH_DELAY_MS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            exitHandler.accept(0);
        }, "desktop-shutdown");
        shutdownThread.setDaemon(true);
        shutdownThread.start();
        Map<String, String> body = new LinkedHashMap<>();
        body.put("status", "shutting_down");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private boolean matches(String actualToken) {
        if (actualToken == null) {
            return false;
        }
        return MessageDigest.isEqual(ipcToken.getBytes(StandardCharsets.UTF_8),
                actualToken.getBytes(StandardCharsets.UTF_8));
    }
}
