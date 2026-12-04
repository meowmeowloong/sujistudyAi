package com.sujistudy.a2a;

import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class A2aAgentCardControllerTest {
    private static final String CARD = "/.well-known/agent-card.json";
    private static final String ETAG = "\"a2a-1.0.1\"";

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new A2aAgentCardController("https://example.test/"))
            .addFilters(new AuthFilter(new TokenService("test-jwt-secret", 1)))
            .build();

    @Test
    void servesPublicAgentCard() throws Exception {
        mvc.perform(get(CARD))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", ETAG))
                .andExpect(header().string("Cache-Control", "max-age=300"))
                .andExpect(jsonPath("$.name").value("速吉学习复习笔记生成 Agent"))
                .andExpect(jsonPath("$.description").value(
                        "从视频、讲义与笔记、课件、习题与测验、真题与作业生成带证据的期末复习笔记，并基于复习笔记出模拟卷。"))
                .andExpect(jsonPath("$.version").value("1.0.1"))
                .andExpect(jsonPath("$.supportedInterfaces[0].url").value("https://example.test/a2a"))
                .andExpect(jsonPath("$.supportedInterfaces[0].protocolBinding").value("JSONRPC"))
                .andExpect(jsonPath("$.supportedInterfaces[0].protocolVersion").value("1.0"))
                .andExpect(jsonPath("$.capabilities.streaming").value(true))
                .andExpect(jsonPath("$.capabilities.pushNotifications").value(false))
                .andExpect(jsonPath("$.capabilities.extendedAgentCard").value(false))
                .andExpect(jsonPath("$.defaultInputModes[0]").value("text/plain"))
                .andExpect(jsonPath("$.defaultOutputModes[0]").value("application/json"))
                .andExpect(jsonPath("$.skills.length()").value(2))
                .andExpect(jsonPath("$.skills[0].id").value("exam-prep-pack"))
                .andExpect(jsonPath("$.skills[0].name").value("生成复习笔记"))
                .andExpect(jsonPath("$.skills[1].id").value("mock-paper"))
                .andExpect(jsonPath("$.skills[1].name").value("出模拟卷"))
                .andExpect(jsonPath("$.securitySchemes.apiKey.apiKeySecurityScheme.location").value("header"))
                .andExpect(jsonPath("$.securitySchemes.apiKey.apiKeySecurityScheme.name").value("X-API-Key"))
                .andExpect(jsonPath("$.securityRequirements[0].schemes.apiKey.list").isArray());
    }

    @Test
    void returnsNotModifiedForMatchingEtag() throws Exception {
        mvc.perform(get(CARD).header("If-None-Match", ETAG))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", ETAG))
                .andExpect(content().string(""));
    }
}
