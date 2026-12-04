package com.sujistudy.a2a;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
public class A2aAgentCardController {
    private static final String ETAG = "\"a2a-1.0.1\"";
    private static final CacheControl CACHE = CacheControl.maxAge(300, TimeUnit.SECONDS);

    private final Map<String, Object> card;

    public A2aAgentCardController(@Value("${SUJISTUDY_A2A_PUBLIC_URL:http://localhost:8080}") String publicUrl) {
        card = Map.of(
                "name", "速吉学习复习笔记生成 Agent",
                "description", "从视频、讲义与笔记、课件、习题与测验、真题与作业生成带证据的期末复习笔记，并基于复习笔记出模拟卷。",
                "supportedInterfaces", List.of(Map.of("url", publicUrl.replaceAll("/+$", "") + "/a2a",
                        "protocolBinding", "JSONRPC", "protocolVersion", "1.0")),
                "version", "1.0.1",
                "capabilities", Map.of("streaming", true, "pushNotifications", false, "extendedAgentCard", false),
                "defaultInputModes", List.of("text/plain", "application/json"),
                "defaultOutputModes", List.of("application/json", "text/plain"),
                "skills", List.of(
                        skill("exam-prep-pack", "生成复习笔记", "根据材料编号生成复习笔记四件，并回传笔记、速查表、易错辨析与模拟卷。",
                                List.of("复习", "考试", "证据"), "{metadata:{skill:'exam-prep-pack', materialIds:[16,15]}}"),
                        skill("mock-paper", "出模拟卷", "基于已生成的复习笔记出一份模拟卷，可限定范围与难度。",
                                List.of("模拟卷", "出题"),
                                "{metadata:{skill:'mock-paper', runId:'...', mockPaperDescription:'只考 TCP 与 HTTP'}}")),
                "securitySchemes", Map.of("apiKey", Map.of("apiKeySecurityScheme",
                        Map.of("location", "header", "name", "X-API-Key", "description", "调用 /a2a 时携带的访问密钥"))),
                "securityRequirements", List.of(Map.of("schemes", Map.of("apiKey", Map.of("list", List.of())))));
    }

    @GetMapping(value = "/.well-known/agent-card.json", produces = "application/json")
    public ResponseEntity<Map<String, Object>> agentCard(WebRequest request) {
        if (request.checkNotModified(ETAG)) {
            return ResponseEntity.status(304).cacheControl(CACHE).eTag(ETAG).build();
        }
        return ResponseEntity.ok().cacheControl(CACHE).eTag(ETAG).body(card);
    }

    private static Map<String, Object> skill(String id, String name, String description, List<String> tags,
                                              String example) {
        return Map.of("id", id, "name", name, "description", description, "tags", tags, "examples", List.of(example),
                "inputModes", List.of("application/json"), "outputModes", List.of("application/json"));
    }
}
