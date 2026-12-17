package com.sujistudy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.assistant.AssistantService;
import com.sujistudy.assistant.AssistantTools;
import com.sujistudy.assistant.AssistantView;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.entity.AssistantMessage;
import com.sujistudy.entity.AssistantSession;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.knowledge.KnowledgeView;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.AssistantMessageMapper;
import com.sujistudy.mapper.AssistantSessionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.QuotaService;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AssistantControllerTest {
    private static final String RUN_ID = "run-1";
    private static final Long USER_ID = 7L;
    private static final String CHAT_PATH = "/api/harness/runs/" + RUN_ID + "/assistant/chat";
    private static final String STREAM_PATH = CHAT_PATH + "/stream";
    private static final String SESSIONS_PATH = "/api/harness/runs/" + RUN_ID + "/assistant/sessions";
    private static final String SESSION_ID = "0a623acf-39d2-4757-b1fb-5cd099254fa7";
    private static final String DETAIL_PATH = SESSIONS_PATH + "/" + SESSION_ID;
    private static final String QUESTION = "{\"message\":\"三次握手怎么开始？\"}";
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 12, 2, 10, 15);
    private static final String RATE_KEY = "sujistudy:guard:assistant:7:rate";
    private static final String STREAM_KEY = "sujistudy:guard:assistant:7:streams";

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PackMapper packs = mock(PackMapper.class);
    private final PackPointMapper points = mock(PackPointMapper.class);
    private final PackEvidenceMapper evidence = mock(PackEvidenceMapper.class);
    private final LlmSupport llm = mock(LlmSupport.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final StringRedisTemplate guardRedis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ZSetOperations<String, String> leases = mock(ZSetOperations.class);
    private final KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
    private final AssistantSessionMapper sessions = mock(AssistantSessionMapper.class);
    private final AssistantMessageMapper messages = mock(AssistantMessageMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TokenService tokens = mock(TokenService.class);
        when(tokens.verify("fixture-token")).thenReturn(new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1));
        when(knowledge.getKnowledge(USER_ID)).thenReturn(KnowledgeView.empty());
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(guardRedis.opsForZSet()).thenReturn(leases);
        var service = new AssistantService(orchestrator, packs, points, evidence, llm, redis, new ObjectMapper(),
                knowledge, null, false, sessions, messages, transactions,
                mock(AssistantTools.class), mock(QuotaService.class));
        var guard = new OperationGuardService(Optional.of(guardRedis), 20, 2, 720, 15, 12, 15);
        mvc = MockMvcBuilders.standaloneSetup(new AssistantController(service, guard))
                .addFilters(new AuthFilter(tokens)).build();

        Pack pack = new Pack();
        pack.setId(10L);
        when(packs.selectOne(any())).thenReturn(pack);
        PackPoint point = new PackPoint();
        point.setId(11L);
        point.setPackId(pack.getId());
        point.setPointName("TCP 三次握手");
        point.setConclusion("发送方先发送 SYN。");
        when(points.selectList(any())).thenReturn(List.of(point));
        PackEvidence row = new PackEvidence();
        row.setId(21L);
        row.setPointId(point.getId());
        row.setSnippet("发送方先发送 SYN。");
        when(evidence.selectList(any())).thenReturn(List.of(row));
    }

    @Test
    void answersAuthenticatedRequestsWithEnrichedCitations() throws Exception {
        when(llm.complete(anyString())).thenReturn("""
                {"answer":"发送方发起握手。","citations":[{"pointId":11,"evidenceId":21},{"pointId":11,"evidenceId":21}]}
                """);

        chat(QUESTION).andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").isNotEmpty())
                .andExpect(jsonPath("$.answer").value("发送方发起握手。"))
                .andExpect(jsonPath("$.citations.length()").value(1))
                .andExpect(jsonPath("$.citations[0].pointId").value(11))
                .andExpect(jsonPath("$.citations[0].pointName").value("TCP 三次握手"))
                .andExpect(jsonPath("$.citations[0].evidenceId").value(21))
                .andExpect(jsonPath("$.citations[0].snippet").value("发送方先发送 SYN。"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void chatAndStreamShareRateLimitAcrossRequests() throws Exception {
        when(guardRedis.execute(any(RedisScript.class), eq(List.of(RATE_KEY)), eq("60")))
                .thenReturn(20L, 21L);
        when(llm.complete(anyString())).thenReturn("""
                {"answer":"回答","citations":[{"pointId":11,"evidenceId":21}]}
                """);

        chat(QUESTION).andExpect(status().isOk());
        stream(QUESTION).andExpect(status().isTooManyRequests())
                .andExpect(request().asyncNotStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("问答请求过于频繁，请稍后再试。"));

        verify(llm, never()).resolveStreamingModel();
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsMoreConcurrentStreamsBeforeModelWork() throws Exception {
        when(guardRedis.execute(any(RedisScript.class), eq(List.of(STREAM_KEY)), anyString(), eq("2"), eq("720000")))
                .thenReturn(0L);

        stream(QUESTION).andExpect(status().isTooManyRequests())
                .andExpect(request().asyncNotStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("同时进行的问答过多，请结束一条对话后再试。"));

        verifyNoInteractions(orchestrator, llm);
    }

    @Test
    @SuppressWarnings("unchecked")
    void givesShortConfiguredLeasesEnoughTimeForTheStreamTimeout() {
        var guard = new OperationGuardService(Optional.of(guardRedis), 20, 2, 1, 15, 12, 15);
        guard.acquireAssistantStream(USER_ID).close();

        verify(guardRedis).execute(any(RedisScript.class), eq(List.of(STREAM_KEY)), anyString(), eq("2"), eq("660000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"done", "provider-error", "startup-error"})
    @SuppressWarnings("unchecked")
    void releasesRedisLeaseOnEveryTerminalModelPath(String terminalPath) throws Exception {
        var leaseId = new AtomicReference<String>();
        when(guardRedis.execute(any(RedisScript.class), eq(List.of(STREAM_KEY)), anyString(), eq("2"), eq("720000")))
                .thenAnswer(call -> {
                    leaseId.set(call.getArgument(2));
                    return 1L;
                });
        if ("startup-error".equals(terminalPath)) {
            when(llm.resolveStreamingModel()).thenThrow(new IllegalStateException("未配置流式聊天模型"));
            stream(QUESTION).andExpect(status().isInternalServerError()).andExpect(request().asyncNotStarted());
        } else {
            stubStream(callbacks -> {
                if ("done".equals(terminalPath)) {
                    callbacks.onDelta("回答\n<<<CITATIONS>>>\n[{\"pointId\":11,\"evidenceId\":21}]");
                    callbacks.onComplete();
                } else {
                    callbacks.onError(new IllegalStateException("fixture provider error"));
                }
            });
            var initial = stream(QUESTION).andExpect(request().asyncStarted()).andReturn();
            var response = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk()).andReturn().getResponse();
            String expectedEvent = "done".equals(terminalPath) ? "event:done" : "event:error";
            assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains(expectedEvent);
        }

        assertThat(leaseId.get()).isNotBlank();
        verify(leases).remove(STREAM_KEY, leaseId.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"message\":null}", "{\"message\":\"  \\t\\n\"}"})
    void rejectsBlankMessages(String body) throws Exception {
        chat(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("请输入问题。"));

        verifyNoInteractions(orchestrator, packs, llm, redis);
    }

    @Test
    void rejectsAnInvalidSessionUuid() throws Exception {
        chat("{\"message\":\"三次握手？\",\"sessionId\":\"invalid\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").isNotEmpty());

        verifyNoInteractions(orchestrator, packs, llm, redis);
    }

    @Test
    void returnsAReadable500ForAnInvalidCitation() throws Exception {
        when(llm.complete(anyString())).thenReturn("""
                {"answer":"发送方发起握手。","citations":[{"pointId":11,"evidenceId":99}]}
                """);

        chat(QUESTION).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("模型返回了无效的复习包引用，请重试。"));

        verifyNoInteractions(redis);
    }

    @Test
    void returns404ForAnAuthenticatedNonOwner() throws Exception {
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenThrow(new MaterialNotFoundException("运行不存在"));

        chat(QUESTION).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("运行不存在"));

        verifyNoInteractions(packs, points, evidence, llm, redis);
    }

    @Test
    void sendsDeltaAndDoneEventsWithStreamingHeaders() throws Exception {
        var callback = new AtomicReference<LlmSupport.StreamCallbacks>();
        stubStream(callback::set);

        var initial = stream(QUESTION).andExpect(request().asyncStarted()).andReturn();
        var callbacks = callback.get();
        callbacks.onDelta("**发送方**");
        assertThat(initial.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("event:delta\ndata:{\"text\":\"**发送方**\"}\n\n");
        callbacks.onDelta("发起握手。\n<<<CITA");
        callbacks.onDelta("TIONS>>>\n[{\"pointId\":11,\"evidenceId\":21}]");
        callbacks.onComplete();
        var response = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-cache"))
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)).andReturn().getResponse();
        var events = response.getContentAsString(StandardCharsets.UTF_8).split("\n\n");

        assertThat(events).hasSize(3);
        assertThat(events[0]).isEqualTo("event:delta\ndata:{\"text\":\"**发送方**\"}");
        assertThat(events[1]).isEqualTo("event:delta\ndata:{\"text\":\"发起握手。\\n\"}");
        assertThat(events[2]).startsWith("event:done\ndata:");
        var done = new ObjectMapper().readTree(events[2].substring("event:done\ndata:".length()));
        assertThat(UUID.fromString(done.path("sessionId").asText())).isNotNull();
        assertThat(done.path("answer").asText()).isEqualTo("**发送方**发起握手。");
        assertThat(done.path("citations").get(0).path("evidenceId").asLong()).isEqualTo(21);
    }

    @Test
    void sendsAndCompletesAnErrorEventAfterStreamingStarts() throws Exception {
        stubStream(callbacks -> {
            callbacks.onDelta("半截答案");
            callbacks.onError(new IllegalStateException("fixture provider error"));
        });

        var initial = stream(QUESTION).andExpect(request().asyncStarted()).andReturn();
        var response = mvc.perform(asyncDispatch(initial)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo("""
                event:delta
                data:{"text":"半截答案"}

                event:error
                data:{"error":"AI 助手生成失败，请重试。"}

                """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"message\":\"问题\",\"sessionId\":\"invalid\"}"})
    void sendsJsonForBadStreamRequests(String body) throws Exception {
        stream(body).andExpect(status().isBadRequest())
                .andExpect(request().asyncNotStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").isNotEmpty());
        verifyNoInteractions(orchestrator, packs, llm, redis);
    }

    @Test
    void sendsJsonWhenAStreamModelCannotBeResolved() throws Exception {
        when(llm.resolveStreamingModel()).thenThrow(new IllegalStateException("未配置流式聊天模型"));

        stream(QUESTION).andExpect(status().isInternalServerError())
                .andExpect(request().asyncNotStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("未配置流式聊天模型"));
    }

    @ParameterizedTest
    @ValueSource(classes = {IOException.class, IllegalStateException.class, IllegalArgumentException.class})
    void cancelsAnEarlyFailedSendWhenTheHandleArrives(Class<? extends Throwable> failure) throws Exception {
        var emitter = mock(SseEmitter.class);
        var lease = mock(OperationGuardService.StreamLease.class);
        var stream = new AssistantController.SseStream(emitter, lease);
        var handle = mock(AssistantService.StreamHandle.class);
        doThrow(failure).when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        stream.onDelta("半截答案");
        assertThat(stream.isClosed()).isTrue();
        stream.attach(handle);
        stream.onDone(new AssistantView(UUID.fromString(SESSION_ID), "完整答案", List.of()));
        stream.onError("生成失败。");

        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(handle).cancel();
        verify(lease).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"completion", "timeout", "error"})
    void cancelsOnEveryEmitterLifecycleCallback(String event) {
        var emitter = mock(SseEmitter.class);
        var lease = mock(OperationGuardService.StreamLease.class);
        var stream = new AssistantController.SseStream(emitter, lease);
        var handle = mock(AssistantService.StreamHandle.class);
        stream.attach(handle);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        switch (event) {
            case "completion" -> verify(emitter).onCompletion(callback.capture());
            case "timeout" -> verify(emitter).onTimeout(callback.capture());
            case "error" -> {
                ArgumentCaptor<Consumer<Throwable>> handler = ArgumentCaptor.captor();
                verify(emitter).onError(handler.capture());
                handler.getValue().accept(new IOException("connection closed"));
                handler.getValue().accept(new IOException("connection closed"));
            }
            default -> throw new AssertionError(event);
        }
        for (Runnable action : callback.getAllValues()) {
            action.run();
            action.run();
        }

        assertThat(stream.isClosed()).isTrue();
        verify(handle).cancel();
        verify(lease).close();
    }

    @Test
    void listsSessionsWithIsoTimestamps() throws Exception {
        when(sessions.selectList(any())).thenReturn(List.of(session()));

        mvc.perform(get(SESSIONS_PATH).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].sessionId").value(SESSION_ID))
                .andExpect(jsonPath("$[0].title").value("三次握手怎么开始？"))
                .andExpect(jsonPath("$[0].messageCount").value(2))
                .andExpect(jsonPath("$[0].createdAt").value("2026-12-02T10:15:00"))
                .andExpect(jsonPath("$[0].updatedAt").value("2026-12-02T10:16:00"));
    }

    @Test
    void returnsSessionMessagesWithCitations() throws Exception {
        when(sessions.selectById(SESSION_ID)).thenReturn(session());
        when(messages.selectList(any())).thenReturn(List.of(
                message(1L, "user", "三次握手怎么开始？", null),
                message(2L, "assistant", "发送方发起握手。", """
                        [{"pointId":11,"pointName":"TCP 三次握手","evidenceId":21,"snippet":"发送方先发送 SYN。"}]
                        """)));

        mvc.perform(get(DETAIL_PATH).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(SESSION_ID))
                .andExpect(jsonPath("$.title").value("三次握手怎么开始？"))
                .andExpect(jsonPath("$.createdAt").value("2026-12-02T10:15:00"))
                .andExpect(jsonPath("$.updatedAt").value("2026-12-02T10:16:00"))
                .andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.messages[0].citations").isEmpty())
                .andExpect(jsonPath("$.messages[1].id").value(2))
                .andExpect(jsonPath("$.messages[1].role").value("assistant"))
                .andExpect(jsonPath("$.messages[1].content").value("发送方发起握手。"))
                .andExpect(jsonPath("$.messages[1].createdAt").value("2026-12-02T10:15:00"))
                .andExpect(jsonPath("$.messages[1].citations[0].pointId").value(11))
                .andExpect(jsonPath("$.messages[1].citations[0].evidenceId").value(21));
    }

    @Test
    void deletesAnOwnedSessionWithNoContent() throws Exception {
        when(sessions.selectOne(any())).thenReturn(session());

        mvc.perform(delete(DETAIL_PATH).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        verify(sessions).deleteById(SESSION_ID);
        verify(redis).delete("sujistudy:chat:7:run-1:" + SESSION_ID);
    }

    @Test
    void returns404WhenTheSessionDoesNotExist() throws Exception {
        mvc.perform(get(DETAIL_PATH).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("助手会话不存在"));
        mvc.perform(delete(DETAIL_PATH).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("助手会话不存在"));

        verifyNoInteractions(messages, redis);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "1-1-1-1-1"})
    void returns400ForAnInvalidSessionIdPath(String sessionId) throws Exception {
        String invalid = SESSIONS_PATH + "/" + sessionId;

        mvc.perform(get(invalid).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("会话编号格式不正确。"));
        mvc.perform(delete(invalid).header("Authorization", "Bearer fixture-token"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("会话编号格式不正确。"));

        verifyNoInteractions(orchestrator, sessions, messages, redis);
    }

    private static AssistantSession session() {
        var row = new AssistantSession();
        row.setId(SESSION_ID);
        row.setRunId(RUN_ID);
        row.setUserId(USER_ID);
        row.setTitle("三次握手怎么开始？");
        row.setMessageCount(2);
        row.setCreatedAt(CREATED_AT);
        row.setUpdatedAt(CREATED_AT.plusMinutes(1));
        return row;
    }

    private static AssistantMessage message(long id, String role, String body, String citations) {
        var row = new AssistantMessage();
        row.setId(id);
        row.setSessionId(SESSION_ID);
        row.setRole(role);
        row.setContent(body);
        row.setCitationsJson(citations);
        row.setCreatedAt(CREATED_AT);
        return row;
    }

    private ResultActions chat(String body) throws Exception {
        return mvc.perform(post(CHAT_PATH).header("Authorization", "Bearer fixture-token")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions stream(String body) throws Exception {
        return mvc.perform(post(STREAM_PATH).header("Authorization", "Bearer fixture-token").content(body)
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM));
    }

    private void stubStream(Consumer<LlmSupport.StreamCallbacks> callback) {
        when(llm.resolveStreamingModel()).thenReturn(mock(StreamingChatModel.class));
        doAnswer(call -> {
            callback.accept(call.getArgument(3));
            return null;
        }).when(llm).stream(any(), anyString(), any(), any());
    }
}
