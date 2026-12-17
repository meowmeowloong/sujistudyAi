package com.sujistudy.assistant;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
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
import com.sujistudy.rag.ChunkRetriever;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.QuotaService;
import com.sujistudy.service.StudyPreferenceService;
import com.sujistudy.service.StudyPreferenceService.StudyPreferenceView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AssistantContextMemoryTest {
    private static final String RUN_ID = "run-1";
    private static final Long USER_ID = 7L;
    private static final Long PACK_ID = 10L;
    private static final UUID SESSION_ID = UUID.fromString("0a623acf-39d2-4757-b1fb-5cd099254fa7");
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 12, 2, 10, 15, 0);
    private static final String SUMMARY_PROMPT_PREFIX = "请将以下学习问答会话的早期内容压缩";
    private static final String SUMMARY = "摘要：用户询问了 TCP 握手流程，助手说明了 SYN。";
    private static final String REPLY = """
            {"answer":"发送方发起握手。","citations":[{"pointId":11,"evidenceId":21}]}
            """;

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PackMapper packs = mock(PackMapper.class);
    private final PackPointMapper points = mock(PackPointMapper.class);
    private final PackEvidenceMapper evidence = mock(PackEvidenceMapper.class);
    private final LlmSupport llm = mock(LlmSupport.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
    private final ChunkRetriever retriever = mock(ChunkRetriever.class);
    private final AssistantSessionMapper sessions = mock(AssistantSessionMapper.class);
    private final AssistantMessageMapper storedMessages = mock(AssistantMessageMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AssistantTools tools = mock(AssistantTools.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final StudyPreferenceService preferences = mock(StudyPreferenceService.class);
    @SuppressWarnings("unchecked")
    private final ListOperations<String, String> redisMessages = mock(ListOperations.class);
    private final ObjectMapper json = new ObjectMapper();
    private ExecutorService summaryExecutor;
    private AssistantService service;

    @BeforeAll
    static void initializeMapping() {
        var mapper = new MapperBuilderAssistant(new MybatisConfiguration(), "assistant-memory-test");
        TableInfoHelper.initTableInfo(mapper, AssistantSession.class);
        TableInfoHelper.initTableInfo(mapper, AssistantMessage.class);
        TableInfoHelper.initTableInfo(mapper, Pack.class);
    }

    @BeforeEach
    void setUp() {
        summaryExecutor = Executors.newSingleThreadExecutor();
        service = new AssistantService(orchestrator, packs, points, evidence, llm, redis, json, knowledge, retriever,
                false, sessions, storedMessages, transactions, tools, quota, preferences, summaryExecutor);
        Pack pack = new Pack();
        pack.setId(PACK_ID);
        when(packs.selectOne(any())).thenReturn(pack);
        when(points.selectList(any())).thenReturn(List.of(point(11L, "TCP 三次握手", "发送方先发送 SYN。")));
        when(evidence.selectList(any())).thenReturn(List.of(evidenceRow(21L, 11L, "发送方先发送 SYN。")));
        when(redis.opsForList()).thenReturn(redisMessages);
        when(knowledge.getKnowledge(USER_ID)).thenReturn(KnowledgeView.empty());
        when(preferences.confirmed(USER_ID)).thenReturn(List.of());
        when(llm.complete(anyString())).thenAnswer(call -> {
            String prompt = call.getArgument(0);
            if (prompt.startsWith(SUMMARY_PROMPT_PREFIX)) {
                return SUMMARY;
            }
            return REPLY;
        });
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @AfterEach
    void tearDown() {
        summaryExecutor.shutdownNow();
        UserContext.clear();
    }

    @Test
    void compressesHistoryOverTwelveTurnsWithoutDeletingMessagesAndInjectsSummaryIntoNextPrompt()
            throws Exception {
        var all = new ArrayList<AssistantMessage>();
        for (int id = 1; id <= 24; id++) {
            all.add(storedMessage(id, id % 2 == 1 ? "user" : "assistant", earlyContent(id)));
        }
        var session = existingSession(24, null, null);
        stubStoredMessages(all);
        when(sessions.selectById(SESSION_ID.toString())).thenReturn(session);
        when(sessions.selectOne(any())).thenReturn(session);
        when(sessions.update(isNull(), any())).thenReturn(1);

        var first = service.chat(RUN_ID, USER_ID, SESSION_ID, "最新问题");

        assertThat(first.answer()).isEqualTo("发送方发起握手。");
        awaitSummaries();
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, times(2)).complete(prompts.capture());
        String summaryPrompt = prompts.getAllValues().stream()
                .filter(prompt -> prompt.startsWith(SUMMARY_PROMPT_PREFIX))
                .findFirst().orElseThrow();
        assertThat(summaryPrompt).contains("早期问题1", "早期回答3").doesNotContain("早期问题4");
        var update = capturedSessionUpdate();
        assertThat(update.getSqlSet().toUpperCase()).contains("SESSION_SUMMARY", "SUMMARY_UP_TO_MSG_ID")
                .doesNotContain("MESSAGE_COUNT", "TITLE");
        assertThat(update.getParamNameValuePairs().values()).contains(SUMMARY, 6L);
        assertThat(all).hasSize(26);
        assertThat(all).extracting(AssistantMessage::getId)
                .containsExactlyElementsOf(java.util.stream.LongStream.rangeClosed(1, 26).boxed().toList());
        verify(storedMessages, never()).deleteById(anyString());
        verify(storedMessages, never()).delete(any(Wrapper.class));
        verify(storedMessages, never()).updateById(any(AssistantMessage.class));

        session.setMessageCount(22);
        session.setSessionSummary(SUMMARY);
        session.setSummaryUpToMsgId(6L);
        service.chat(RUN_ID, USER_ID, SESSION_ID, "后续问题");

        var allPrompts = ArgumentCaptor.forClass(String.class);
        verify(llm, atLeast(3)).complete(allPrompts.capture());
        String nextPrompt = allPrompts.getAllValues().stream()
                .filter(prompt -> prompt.contains("\"message\":\"后续问题\""))
                .findFirst().orElseThrow();
        assertThat(nextPrompt).contains("历史对话摘要仅作早期背景参考");
        JsonNode input = inputFrom(nextPrompt);
        assertThat(input.path("sessionSummary").textValue()).isEqualTo(SUMMARY);
        assertThat(input.path("history").size()).isEqualTo(20);
        assertThat(input.has("preferences")).isFalse();
    }

    @Test
    void doesNotCompressAtExactlyTwentyFourMessages() throws Exception {
        var all = new ArrayList<AssistantMessage>();
        for (int id = 1; id <= 22; id++) {
            all.add(storedMessage(id, id % 2 == 1 ? "user" : "assistant", earlyContent(id)));
        }
        var session = existingSession(22, null, null);
        stubStoredMessages(all);
        when(sessions.selectById(SESSION_ID.toString())).thenReturn(session);
        when(sessions.selectOne(any())).thenReturn(session);

        service.chat(RUN_ID, USER_ID, SESSION_ID, "最新问题");

        awaitSummaries();
        verify(llm, times(1)).complete(anyString());
        verify(sessions, never()).update(any(), any());
        verify(storedMessages, never()).deleteById(anyString());
        assertThat(session.getMessageCount()).isEqualTo(24);
        assertThat(session.getSessionSummary()).isNull();
    }

    @Test
    void summaryModelFailurePreservesStoredMessagesAndDoesNotBlockTheNextTurn() throws Exception {
        List<AssistantMessage> all = Collections.synchronizedList(new ArrayList<>());
        for (int id = 1; id <= 24; id++) {
            all.add(storedMessage(id, id % 2 == 1 ? "user" : "assistant", earlyContent(id)));
        }
        List<String> originalContents = all.stream().map(AssistantMessage::getContent).toList();
        var session = existingSession(24, null, null);
        stubStoredMessages(all);
        when(sessions.selectById(SESSION_ID.toString())).thenReturn(session);
        when(sessions.selectOne(any())).thenReturn(session);
        var summaryEntered = new CountDownLatch(1);
        var releaseSummary = new CountDownLatch(1);
        Thread chatThread = Thread.currentThread();
        doAnswer(call -> {
            String prompt = call.getArgument(0);
            if (prompt.startsWith(SUMMARY_PROMPT_PREFIX)) {
                assertThat(Thread.currentThread()).isNotSameAs(chatThread);
                assertThat(UserContext.current()).isEqualTo(USER_ID);
                summaryEntered.countDown();
                assertThat(releaseSummary.await(5, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("摘要模型 503");
            }
            return REPLY;
        }).when(llm).complete(anyString());

        try {
            var first = service.chat(RUN_ID, USER_ID, SESSION_ID, "最新问题");
            assertThat(summaryEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(first.answer()).isEqualTo("发送方发起握手。");
        } finally {
            releaseSummary.countDown();
        }
        awaitSummaries();
        assertThat(all).hasSize(26);
        assertThat(session.getSessionSummary()).isNull();
        assertThat(session.getSummaryUpToMsgId()).isNull();

        var second = service.chat(RUN_ID, USER_ID, SESSION_ID, "接下来发送什么？");
        awaitSummaries();

        assertThat(second.answer()).isEqualTo("发送方发起握手。");
        assertThat(all).hasSize(28);
        assertThat(all.subList(0, 24)).extracting(AssistantMessage::getContent)
                .containsExactlyElementsOf(originalContents);
        assertThat(all.subList(24, 28)).extracting(AssistantMessage::getContent)
                .containsExactly("最新问题", "发送方发起握手。", "接下来发送什么？", "发送方发起握手。");
        assertThat(session.getMessageCount()).isEqualTo(28);
        verify(sessions, never()).update(any(), any());
        verify(storedMessages, never()).deleteById(anyString());
        verify(storedMessages, never()).delete(any(Wrapper.class));
        verify(storedMessages, never()).updateById(any(AssistantMessage.class));
        assertThat(session.getSessionSummary()).isNull();
        assertThat(session.getSummaryUpToMsgId()).isNull();

        var prompts = ArgumentCaptor.forClass(String.class);
        verify(llm, atLeast(3)).complete(prompts.capture());
        String nextPrompt = prompts.getAllValues().stream()
                .filter(prompt -> prompt.contains("\"message\":\"接下来发送什么？\""))
                .findFirst().orElseThrow();
        JsonNode input = inputFrom(nextPrompt);
        assertThat(input.has("sessionSummary")).isFalse();
        assertThat(input.path("history").size()).isEqualTo(20);
        assertThat(input.path("history").toString()).contains("最新问题", "发送方发起握手。");
    }

    @Test
    void injectsOnlyConfirmedPreferencesWithNonOverridePolicyIntoThePrompt() throws Exception {
        when(preferences.confirmed(USER_ID)).thenReturn(List.of(
                new StudyPreferenceView(1L, "explain_style", "先给结论再推导", true,
                        "2026-12-01T10:02:00")));
        when(sessions.insert(any(AssistantSession.class))).thenReturn(1);
        when(storedMessages.insert(any(AssistantMessage.class))).thenAnswer(call -> {
            call.<AssistantMessage>getArgument(0).setId(1L);
            return 1;
        });

        service.chat(RUN_ID, USER_ID, null, "三次握手怎么开始？");

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(llm).complete(prompt.capture());
        assertThat(prompt.getValue()).contains("学习偏好仅影响讲解风格与详略，绝不覆盖材料原文、公式或真题事实");
        JsonNode input = inputFrom(prompt.getValue());
        assertThat(input.path("preferences").get(0).path("prefKey").textValue()).isEqualTo("explain_style");
        assertThat(input.path("preferences").get(0).path("prefValue").textValue()).isEqualTo("先给结论再推导");
        assertThat(input.has("sessionSummary")).isFalse();
        verify(preferences).confirmed(USER_ID);
    }

    private void stubStoredMessages(List<AssistantMessage> all) {
        when(storedMessages.selectList(any())).thenAnswer(call -> {
            Wrapper<AssistantMessage> query = call.getArgument(0);
            String sql = query.getSqlSegment().toUpperCase();
            List<AssistantMessage> snapshot = new ArrayList<>(all);
            if (sql.contains("DESC")) {
                Collections.reverse(snapshot);
                return snapshot.subList(0, Math.min(20, snapshot.size()));
            }
            return snapshot;
        });
        when(storedMessages.insert(any(AssistantMessage.class))).thenAnswer(call -> {
            AssistantMessage row = call.getArgument(0);
            row.setId((long) all.size() + 1);
            all.add(row);
            return 1;
        });
    }

    private void awaitSummaries() throws Exception {
        summaryExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private LambdaUpdateWrapper<AssistantSession> capturedSessionUpdate() {
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(sessions).update(isNull(), captor.capture());
        return (LambdaUpdateWrapper<AssistantSession>) captor.getValue();
    }

    private JsonNode inputFrom(String prompt) throws Exception {
        return json.readTree(prompt.substring(prompt.lastIndexOf('\n') + 1));
    }

    private static String earlyContent(int id) {
        boolean user = id % 2 == 1;
        int turn = (id + 1) / 2;
        return user ? "早期问题" + turn : "早期回答" + turn;
    }

    private static AssistantSession existingSession(int messageCount, String summary, Long summaryUpTo) {
        var session = new AssistantSession();
        session.setId(SESSION_ID.toString());
        session.setRunId(RUN_ID);
        session.setUserId(USER_ID);
        session.setTitle("TCP 三次握手怎么开始？");
        session.setMessageCount(messageCount);
        session.setSessionSummary(summary);
        session.setSummaryUpToMsgId(summaryUpTo);
        session.setCreatedAt(CREATED_AT);
        session.setUpdatedAt(CREATED_AT);
        return session;
    }

    private static AssistantMessage storedMessage(long id, String role, String content) {
        var row = new AssistantMessage();
        row.setId(id);
        row.setSessionId(SESSION_ID.toString());
        row.setRole(role);
        row.setContent(content);
        row.setCreatedAt(CREATED_AT);
        return row;
    }

    private static PackPoint point(long id, String name, String conclusion) {
        var point = new PackPoint();
        point.setId(id);
        point.setPackId(PACK_ID);
        point.setPointName(name);
        point.setConclusion(conclusion);
        return point;
    }

    private static PackEvidence evidenceRow(long id, long pointId, String snippet) {
        var row = new PackEvidence();
        row.setId(id);
        row.setPointId(pointId);
        row.setSnippet(snippet);
        return row;
    }
}
