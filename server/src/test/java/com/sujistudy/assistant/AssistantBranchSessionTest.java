package com.sujistudy.assistant;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.assistant.AssistantView.AssistantMessageItem;
import com.sujistudy.assistant.AssistantView.AssistantSessionDetail;
import com.sujistudy.assistant.AssistantView.AssistantSessionSummary;
import com.sujistudy.assistant.AssistantView.Citation;
import com.sujistudy.assistant.AssistantView.ToolEvent;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.controller.AssistantController;
import com.sujistudy.entity.AssistantMessage;
import com.sujistudy.entity.AssistantSession;
import com.sujistudy.entity.HarnessRun;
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
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.QuotaService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AssistantBranchSessionTest {
    private static final String RUN_ID = "run-1";
    private static final Long USER_ID = 7L;
    private static final String SOURCE_ID = "0a623acf-39d2-4757-b1fb-5cd099254fa7";
    private static final UUID SOURCE_UUID = UUID.fromString(SOURCE_ID);
    private static final String OTHER_SESSION_ID = "11111111-2222-3333-4444-555555555555";
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 12, 2, 10, 15);
    private static final String TITLE = "三次握手怎么开始？";
    private static final String CITATIONS_JSON = """
            [{"pointId":11,"pointName":"TCP 三次握手","evidenceId":21,"snippet":"发送方先发送 SYN。"}]
            """;
    private static final String TOOLS_JSON = """
            [{"callId":"call-1","name":"generate_mock_paper","status":"completed","summary":"已提交模拟卷生成任务。","runId":"run-1"}]
            """;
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
    private final AssistantMessageMapper messages = mock(AssistantMessageMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AssistantTools tools = mock(AssistantTools.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, AssistantSession> sessionStore = new LinkedHashMap<>();
    private final Map<Long, AssistantMessage> messageStore = new LinkedHashMap<>();
    private final AtomicLong nextMessageId = new AtomicLong();
    private AssistantService service;
    private MockMvc mvc;

    @BeforeAll
    static void initializeMapping() {
        var mapper = new MapperBuilderAssistant(new MybatisConfiguration(), "assistant-branch-test");
        TableInfoHelper.initTableInfo(mapper, AssistantSession.class);
        TableInfoHelper.initTableInfo(mapper, AssistantMessage.class);
        TableInfoHelper.initTableInfo(mapper, Pack.class);
    }

    @BeforeEach
    void setUp() {
        sessionStore.clear();
        messageStore.clear();
        nextMessageId.set(100);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(sessions.insert(any(AssistantSession.class))).thenAnswer(call -> {
            AssistantSession row = call.getArgument(0);
            sessionStore.put(row.getId(), copySession(row));
            return 1;
        });
        when(sessions.updateById(any(AssistantSession.class))).thenAnswer(call -> {
            AssistantSession row = call.getArgument(0);
            sessionStore.put(row.getId(), copySession(row));
            return 1;
        });
        when(sessions.selectById(any())).thenAnswer(call -> {
            Object id = call.getArgument(0);
            return copySession(sessionStore.get(String.valueOf(id)));
        });
        when(sessions.selectOne(any()))
                .thenAnswer(call -> copySession(sessionStore.get(firstStringParam(call.getArgument(0)))));
        when(messages.insert(any(AssistantMessage.class))).thenAnswer(call -> {
            AssistantMessage row = call.getArgument(0);
            if (row.getId() == null) {
                row.setId(nextMessageId.incrementAndGet());
            }
            messageStore.put(row.getId(), copyMessage(row));
            return 1;
        });
        when(messages.selectById(any())).thenAnswer(call -> {
            Object argument = call.getArgument(0);
            if (argument instanceof Number number) {
                return copyMessage(messageStore.get(number.longValue()));
            }
            return null;
        });
        when(messages.selectList(any())).thenAnswer(call -> {
            Object query = call.getArgument(0);
            String sql = "";
            if (query instanceof AbstractWrapper<?, ?, ?> wrapper) {
                sql = wrapper.getSqlSegment();
            }
            String sessionId = firstStringParam(query);
            Long bound = firstLongParam(query);
            boolean descending = sql.contains("ORDER BY id DESC");
            Comparator<AssistantMessage> order = Comparator.comparing(AssistantMessage::getId,
                    descending ? Comparator.<Long>reverseOrder() : Comparator.<Long>naturalOrder());
            List<AssistantMessage> rows = messageStore.values().stream()
                    .filter(row -> Objects.equals(sessionId, row.getSessionId()))
                    .filter(row -> bound == null || row.getId() <= bound)
                    .sorted(order)
                    .map(AssistantBranchSessionTest::copyMessage)
                    .collect(Collectors.toCollection(ArrayList::new));
            if (sql.contains("LIMIT 20") && rows.size() > 20) {
                return new ArrayList<>(rows.subList(0, 20));
            }
            return rows;
        });
        when(packs.selectOne(any())).thenReturn(pack());
        when(packs.selectList(any())).thenReturn(List.of());
        when(points.selectList(any())).thenReturn(List.of(pointRow()));
        when(evidence.selectList(any())).thenReturn(List.of(evidenceRow()));
        when(knowledge.getKnowledge(USER_ID)).thenReturn(KnowledgeView.empty());
        when(llm.complete(anyString())).thenReturn(REPLY);
        when(orchestrator.requireOwnedRun(anyString(), any())).thenReturn(new HarnessRun());

        service = new AssistantService(orchestrator, packs, points, evidence, llm, redis, json, knowledge,
                retriever, false, sessions, messages, transactions, tools, quota);
        TokenService tokens = mock(TokenService.class);
        when(tokens.verify("fixture-token"))
                .thenReturn(new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1));
        mvc = MockMvcBuilders.standaloneSetup(new AssistantController(service))
                .addFilters(new AuthFilter(tokens)).build();
    }

    @Test
    void branchesOnlyMessagesUpToTheSelectedMessageAndKeepsParentHistoryIntact() {
        seedSource();

        AssistantSessionDetail detail = service.branchSession(RUN_ID, USER_ID, SOURCE_UUID, 2L);

        assertThat(detail.sessionId()).isNotEqualTo(SOURCE_UUID);
        assertThat(detail.parentSessionId()).isEqualTo(SOURCE_ID);
        assertThat(detail.branchUpToMsgId()).isEqualTo(2L);
        assertThat(detail.runId()).isEqualTo(RUN_ID);
        assertThat(detail.title()).isEqualTo("分支 · " + TITLE);
        assertThat(detail.messages()).extracting(AssistantMessageItem::role)
                .containsExactly("user", "assistant");
        assertThat(detail.messages()).extracting(AssistantMessageItem::content)
                .containsExactly("三次握手怎么开始？", "发送方发起握手。");
        assertThat(detail.messages()).extracting(AssistantMessageItem::id)
                .doesNotContain(1L, 2L, 3L).doesNotHaveDuplicates();
        assertThat(detail.messages().get(0).createdAt()).isEqualTo("2026-12-02T10:15:00");
        assertThat(detail.messages().get(1).createdAt()).isEqualTo("2026-12-02T10:16:00");
        assertThat(detail.messages().get(1).citations()).containsExactly(
                new Citation(11L, "TCP 三次握手", 21L, "发送方先发送 SYN。"));
        assertThat(detail.messages().get(1).tools()).extracting(ToolEvent::callId).containsExactly("call-1");
        assertThat(detail.messages()).allSatisfy(item ->
                assertThat(messageStore.get(item.id()).getSessionId()).isEqualTo(detail.sessionId().toString()));

        AssistantSession child = sessionStore.get(detail.sessionId().toString());
        assertThat(child).isNotNull();
        assertThat(child.getRunId()).isEqualTo(RUN_ID);
        assertThat(child.getUserId()).isEqualTo(USER_ID);
        assertThat(child.getMessageCount()).isEqualTo(2);
        assertThat(child.getParentSessionId()).isEqualTo(SOURCE_ID);
        assertThat(child.getBranchUpToMsgId()).isEqualTo(2L);
        assertThat(child.getSessionSummary()).isNull();
        assertThat(child.getSummaryUpToMsgId()).isNull();

        AssistantSession source = sessionStore.get(SOURCE_ID);
        assertThat(source.getMessageCount()).isEqualTo(3);
        assertThat(source.getTitle()).isEqualTo(TITLE);
        assertThat(source.getParentSessionId()).isNull();
        assertThat(source.getBranchUpToMsgId()).isNull();
        assertThat(messageStore.values().stream().filter(row -> SOURCE_ID.equals(row.getSessionId()))
                .map(AssistantMessage::getId).toList()).containsExactly(1L, 2L, 3L);

        verify(messages).selectList(argThat(query -> {
            String sql = query.getSqlSegment();
            return sql.contains("session_id =") && sql.contains("id <=") && sql.endsWith("ORDER BY id ASC");
        }));
        ArgumentCaptor<AssistantSession> inserted = ArgumentCaptor.forClass(AssistantSession.class);
        verify(sessions).insert(inserted.capture());
        assertThat(inserted.getValue().getId()).isEqualTo(detail.sessionId().toString());
    }

    @Test
    void branchAndParentKeepIndependentHistoryWhenEitherSideAppends() {
        seedSource();
        AssistantSessionDetail branch = service.branchSession(RUN_ID, USER_ID, SOURCE_UUID, 2L);
        String childId = branch.sessionId().toString();

        AssistantView childReply = service.chat(RUN_ID, USER_ID, branch.sessionId(), "子会话追问");
        assertThat(childReply.messageId()).isNotNull();
        AssistantSessionDetail childAfterChat = service.getSession(RUN_ID, USER_ID, branch.sessionId());
        assertThat(childAfterChat.messages()).extracting(AssistantMessageItem::content)
                .containsExactly("三次握手怎么开始？", "发送方发起握手。", "子会话追问", "发送方发起握手。");
        assertThat(childAfterChat.parentSessionId()).isEqualTo(SOURCE_ID);
        assertThat(childAfterChat.branchUpToMsgId()).isEqualTo(2L);
        AssistantSession sourceAfterChildChat = sessionStore.get(SOURCE_ID);
        assertThat(sourceAfterChildChat.getMessageCount()).isEqualTo(3);
        assertThat(sourceAfterChildChat.getTitle()).isEqualTo(TITLE);
        assertThat(sourceAfterChildChat.getUpdatedAt()).isEqualTo(CREATED_AT.plusMinutes(1));

        AssistantSessionDetail parentBefore = service.getSession(RUN_ID, USER_ID, SOURCE_UUID);
        assertThat(parentBefore.messages()).extracting(AssistantMessageItem::content)
                .containsExactly("三次握手怎么开始？", "发送方发起握手。", "四次挥手呢？");
        assertThat(sessionStore.get(SOURCE_ID).getMessageCount()).isEqualTo(3);

        AssistantView parentReply = service.chat(RUN_ID, USER_ID, SOURCE_UUID, "父会话追问");
        assertThat(parentReply.messageId()).isNotNull();
        AssistantSessionDetail parentAfterChat = service.getSession(RUN_ID, USER_ID, SOURCE_UUID);
        assertThat(parentAfterChat.messages()).extracting(AssistantMessageItem::content)
                .containsExactly("三次握手怎么开始？", "发送方发起握手。", "四次挥手呢？", "父会话追问", "发送方发起握手。");
        assertThat(sessionStore.get(SOURCE_ID).getMessageCount()).isEqualTo(5);

        AssistantSessionDetail childAfterParentChat = service.getSession(RUN_ID, USER_ID, branch.sessionId());
        assertThat(childAfterParentChat.messages()).extracting(AssistantMessageItem::content)
                .containsExactly("三次握手怎么开始？", "发送方发起握手。", "子会话追问", "发送方发起握手。");
        assertThat(childAfterParentChat.messages()).extracting(AssistantMessageItem::id)
                .containsExactlyElementsOf(childAfterChat.messages().stream()
                        .map(AssistantMessageItem::id).toList());
        assertThat(childAfterParentChat.messages().get(1).citations()).containsExactly(
                new Citation(11L, "TCP 三次握手", 21L, "发送方先发送 SYN。"));
        assertThat(childAfterParentChat.messages().get(1).tools()).extracting(ToolEvent::callId)
                .containsExactly("call-1");
        assertThat(sessionStore.get(childId).getMessageCount()).isEqualTo(4);
        assertThat(sessionStore.get(childId).getParentSessionId()).isEqualTo(SOURCE_ID);
    }

    @Test
    void chatReturnsThePersistedAssistantMessageId() {
        AssistantView reply = service.chat(RUN_ID, USER_ID, null, TITLE);

        assertThat(reply.messageId()).isNotNull();
        AssistantSessionDetail detail = service.getSession(RUN_ID, USER_ID, reply.sessionId());
        assertThat(detail.messages()).hasSize(2);
        assertThat(detail.messages().get(1).id()).isEqualTo(reply.messageId());
        assertThat(detail.messages().get(1).role()).isEqualTo("assistant");
        assertThat(detail.messages().get(0).id()).isNotEqualTo(reply.messageId());
        assertThat(messageStore.get(reply.messageId()).getContent()).isEqualTo("发送方发起握手。");
    }

    @Test
    void listSessionsCarriesBranchMetadata() {
        var child = new AssistantSession();
        child.setId(OTHER_SESSION_ID);
        child.setRunId(RUN_ID);
        child.setUserId(USER_ID);
        child.setTitle("分支 · " + TITLE);
        child.setMessageCount(2);
        child.setParentSessionId(SOURCE_ID);
        child.setBranchUpToMsgId(2L);
        child.setCreatedAt(CREATED_AT);
        child.setUpdatedAt(CREATED_AT.plusMinutes(1));
        when(sessions.selectList(any())).thenReturn(List.of(child));

        List<AssistantSessionSummary> summaries = service.listSessions(RUN_ID, USER_ID);

        assertThat(summaries).containsExactly(new AssistantSessionSummary(
                UUID.fromString(OTHER_SESSION_ID), "分支 · " + TITLE, 2, "2026-12-02T10:15:00",
                "2026-12-02T10:16:00", RUN_ID, null, SOURCE_ID, 2L));
    }

    @Test
    void branchTitleAddsPrefixOnceAndTruncatesByCodePoint() {
        seedSource();
        sessionStore.get(SOURCE_ID).setTitle("讲".repeat(34) + "📘尾部");

        AssistantSessionDetail truncated = service.branchSession(null, USER_ID, SOURCE_UUID, 2L);

        assertThat(truncated.title()).startsWith("分支 · ");
        assertThat(truncated.title()).endsWith("📘");
        assertThat(truncated.title().codePointCount(0, truncated.title().length())).isEqualTo(40);

        sessionStore.get(SOURCE_ID).setTitle("分支 · 原分支标题");
        AssistantSessionDetail existingPrefix = service.branchSession(null, USER_ID, SOURCE_UUID, 2L);
        assertThat(existingPrefix.title()).isEqualTo("分支 · 原分支标题");
    }

    @Test
    void rejectsInvalidMessageIdsAndMissingSourceSession() {
        seedSource();

        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("请指定有效的分支消息编号");
        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, 0L))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("请指定有效的分支消息编号");
        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, -3L))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("请指定有效的分支消息编号");
        assertThatThrownBy(() -> service.branchSession(null, USER_ID, null, 2L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("助手会话不存在");

        verify(sessions, never()).insert(any(AssistantSession.class));
    }

    @Test
    void rejectsMessagesThatDoNotBelongToTheSourceSession() {
        seedSource();
        storeMessage(50L, OTHER_SESSION_ID, "user", "别的会话", null, null, CREATED_AT);

        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, 50L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("分支消息不存在");
        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, 999L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("分支消息不存在");

        verify(sessions, never()).insert(any(AssistantSession.class));
        verify(messages, never()).insert(any(AssistantMessage.class));
    }

    @Test
    void rejectsNonOwnedSessionsAndMismatchedRuns() {
        seedSource();
        when(orchestrator.requireOwnedRun("other-run", USER_ID))
                .thenThrow(new MaterialNotFoundException("运行不存在"));

        assertThatThrownBy(() -> service.branchSession("other-run", USER_ID, SOURCE_UUID, 2L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("运行不存在");

        sessionStore.get(SOURCE_ID).setRunId("run-2");
        assertThatThrownBy(() -> service.branchSession(RUN_ID, USER_ID, SOURCE_UUID, 2L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("助手会话不存在");

        sessionStore.get(SOURCE_ID).setRunId(RUN_ID);
        sessionStore.get(SOURCE_ID).setUserId(8L);
        assertThatThrownBy(() -> service.branchSession(null, USER_ID, SOURCE_UUID, 2L))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("助手会话不存在");

        verify(sessions, never()).insert(any(AssistantSession.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/assistant/sessions/" + SOURCE_ID + "/branch",
            "/api/harness/runs/" + RUN_ID + "/assistant/sessions/" + SOURCE_ID + "/branch"
    })
    void createsABranchWith201ThroughBothRouteFamilies(String path) throws Exception {
        seedSource();

        mvc.perform(post(path).header("Authorization", "Bearer fixture-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"messageId\":2}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sessionId").isNotEmpty())
                .andExpect(jsonPath("$.title").value("分支 · " + TITLE))
                .andExpect(jsonPath("$.runId").value(RUN_ID))
                .andExpect(jsonPath("$.parentSessionId").value(SOURCE_ID))
                .andExpect(jsonPath("$.branchUpToMsgId").value(2))
                .andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.messages[0].content").value("三次握手怎么开始？"))
                .andExpect(jsonPath("$.messages[1].role").value("assistant"))
                .andExpect(jsonPath("$.messages[1].content").value("发送方发起握手。"))
                .andExpect(jsonPath("$.messages[1].citations[0].evidenceId").value(21))
                .andExpect(jsonPath("$.messages[1].tools[0].status").value("completed"));

        assertThat(sessionStore).hasSize(2);
        assertThat(messageStore).hasSize(5);
    }

    @Test
    void returns400ForMissingOrNonPositiveMessageId() throws Exception {
        seedSource();

        for (String body : List.of("{}", "{\"messageId\":0}", "{\"messageId\":-2}")) {
            mvc.perform(post("/api/assistant/sessions/" + SOURCE_ID + "/branch")
                            .header("Authorization", "Bearer fixture-token")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("请指定有效的分支消息编号"));
        }
        verify(sessions, never()).insert(any(AssistantSession.class));
    }

    @Test
    void returns404ForAnotherSessionsMessageOrANonOwnedSession() throws Exception {
        seedSource();
        storeMessage(50L, OTHER_SESSION_ID, "user", "别的会话", null, null, CREATED_AT);

        mvc.perform(post("/api/harness/runs/" + RUN_ID + "/assistant/sessions/" + SOURCE_ID + "/branch")
                        .header("Authorization", "Bearer fixture-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"messageId\":50}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("分支消息不存在"));

        sessionStore.get(SOURCE_ID).setUserId(8L);
        mvc.perform(post("/api/assistant/sessions/" + SOURCE_ID + "/branch")
                        .header("Authorization", "Bearer fixture-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"messageId\":2}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("助手会话不存在"));

        verify(sessions, never()).insert(any(AssistantSession.class));
    }

    private void seedSource() {
        var session = new AssistantSession();
        session.setId(SOURCE_ID);
        session.setRunId(RUN_ID);
        session.setUserId(USER_ID);
        session.setTitle(TITLE);
        session.setMessageCount(3);
        session.setCreatedAt(CREATED_AT);
        session.setUpdatedAt(CREATED_AT.plusMinutes(1));
        sessionStore.put(SOURCE_ID, session);
        storeMessage(1L, SOURCE_ID, "user", "三次握手怎么开始？", null, null, CREATED_AT);
        storeMessage(2L, SOURCE_ID, "assistant", "发送方发起握手。", CITATIONS_JSON, TOOLS_JSON,
                CREATED_AT.plusMinutes(1));
        storeMessage(3L, SOURCE_ID, "user", "四次挥手呢？", null, null, CREATED_AT.plusMinutes(2));
    }

    private void storeMessage(long id, String sessionId, String role, String content, String citationsJson,
                              String toolsJson, LocalDateTime createdAt) {
        var row = new AssistantMessage();
        row.setId(id);
        row.setSessionId(sessionId);
        row.setRole(role);
        row.setContent(content);
        row.setCitationsJson(citationsJson);
        row.setToolsJson(toolsJson);
        row.setCreatedAt(createdAt);
        messageStore.put(id, row);
    }

    private static Pack pack() {
        var pack = new Pack();
        pack.setId(10L);
        return pack;
    }

    private static PackPoint pointRow() {
        var point = new PackPoint();
        point.setId(11L);
        point.setPackId(10L);
        point.setPointName("TCP 三次握手");
        point.setConclusion("发送方先发送 SYN。");
        return point;
    }

    private static PackEvidence evidenceRow() {
        var row = new PackEvidence();
        row.setId(21L);
        row.setPointId(11L);
        row.setSnippet("发送方先发送 SYN。");
        return row;
    }

    private static AssistantSession copySession(AssistantSession source) {
        if (source == null) {
            return null;
        }
        var copy = new AssistantSession();
        copy.setId(source.getId());
        copy.setRunId(source.getRunId());
        copy.setUserId(source.getUserId());
        copy.setTitle(source.getTitle());
        copy.setMessageCount(source.getMessageCount());
        copy.setSessionSummary(source.getSessionSummary());
        copy.setSummaryUpToMsgId(source.getSummaryUpToMsgId());
        copy.setParentSessionId(source.getParentSessionId());
        copy.setBranchUpToMsgId(source.getBranchUpToMsgId());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }

    private static AssistantMessage copyMessage(AssistantMessage source) {
        if (source == null) {
            return null;
        }
        var copy = new AssistantMessage();
        copy.setId(source.getId());
        copy.setSessionId(source.getSessionId());
        copy.setRole(source.getRole());
        copy.setContent(source.getContent());
        copy.setCitationsJson(source.getCitationsJson());
        copy.setToolsJson(source.getToolsJson());
        copy.setCreatedAt(source.getCreatedAt());
        return copy;
    }

    private static Map<String, Object> params(Object query) {
        if (query instanceof AbstractWrapper<?, ?, ?> wrapper) {
            wrapper.getSqlSegment();
            return wrapper.getParamNameValuePairs();
        }
        return Map.of();
    }

    private static String firstStringParam(Object query) {
        for (Object value : params(query).values()) {
            if (value instanceof String text) {
                return text;
            }
        }
        return null;
    }

    private static Long firstLongParam(Object query) {
        for (Object value : params(query).values()) {
            if (value instanceof Number number) {
                return number.longValue();
            }
        }
        return null;
    }
}
