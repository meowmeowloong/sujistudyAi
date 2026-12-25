package com.sujistudy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.assistant.AssistantTools;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.knowledge.KnowledgeView;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.rag.Chunk;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.ChunkRetriever;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.MockAttemptService;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpControllerTest {
    private static final long USER_ID = 7L;
    private static final String RUN_ID = "run-1";
    private static final String AUTH = "Bearer fixture-token";
    private static final String MCP_PATH = "/api/mcp";

    private final HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
    private final PaperService papers = mock(PaperService.class);
    private final MockAttemptService attempts = mock(MockAttemptService.class);
    private final OperationGuardService guard = mock(OperationGuardService.class);
    private final QuotaService quota = mock(QuotaService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final RedisLock lock = mock(RedisLock.class);
    private final ChunkRetriever retriever = mock(ChunkRetriever.class);
    private final KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AssistantTools tools = new AssistantTools(orchestrator, papers, attempts, guard, quota, models, lock,
            retriever, knowledge);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TokenService tokens = mock(TokenService.class);
        var claims = new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1);
        when(tokens.verify("fixture-token")).thenReturn(claims);
        mvc = MockMvcBuilders.standaloneSetup(new McpController(tools, json))
                .addFilters(new AuthFilter(tokens))
                .build();
    }

    @Test
    void requiresBearerTokenThroughTheExistingAuthFilter() throws Exception {
        mvc.perform(post(MCP_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void initializesWithRequestedOrDefaultProtocolVersionAndCapabilities() throws Exception {
        JsonNode requested = rpc("""
                {"jsonrpc":"2.0","id":1,"method":"initialize",
                 "params":{"protocolVersion":"2024-11-05","capabilities":{},
                           "clientInfo":{"name":"fixture-client","version":"1.0"}}}
                """);
        assertThat(requested.path("jsonrpc").textValue()).isEqualTo("2.0");
        assertThat(requested.path("id").intValue()).isEqualTo(1);
        assertThat(requested.path("result").path("protocolVersion").textValue()).isEqualTo("2024-11-05");
        assertThat(requested.path("result").path("capabilities").path("tools").isObject()).isTrue();
        assertThat(requested.path("result").path("serverInfo").path("name").textValue()).isEqualTo("sujistudy");
        assertThat(requested.path("result").path("serverInfo").path("version").textValue()).isNotBlank();

        JsonNode fallback = rpc("{\"jsonrpc\":\"2.0\",\"id\":\"init-2\",\"method\":\"initialize\"}");
        assertThat(fallback.path("id").textValue()).isEqualTo("init-2");
        assertThat(fallback.path("result").path("protocolVersion").textValue()).isEqualTo("2024-11-05");
        mvc.perform(post(MCP_PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", AUTH)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());
        assertThat(rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}").path("result").isObject()).isTrue();
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void listsOnlyReadOnlyToolsWithJsonSchema() throws Exception {
        JsonNode response = rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");

        JsonNode toolsNode = response.path("result").path("tools");
        assertThat(toolsNode.size()).isEqualTo(2);
        assertThat(toolsNode.get(0).path("name").textValue()).isEqualTo("search_material_evidence");
        assertThat(toolsNode.get(1).path("name").textValue()).isEqualTo("get_weak_points");
        assertThat(toolsNode.get(0).path("description").textValue()).contains("仅读取");
        JsonNode searchSchema = toolsNode.get(0).path("inputSchema");
        assertThat(searchSchema.path("type").textValue()).isEqualTo("object");
        assertThat(searchSchema.path("properties").path("query").path("type").textValue()).isEqualTo("string");
        assertThat(searchSchema.path("properties").path("runId").path("type").textValue()).isEqualTo("string");
        assertThat(searchSchema.path("properties").path("limit").path("type").textValue()).isEqualTo("integer");
        assertThat(searchSchema.path("required").get(0).textValue()).isEqualTo("query");
        assertThat(searchSchema.path("additionalProperties").booleanValue()).isFalse();
        JsonNode weakSchema = toolsNode.get(1).path("inputSchema");
        assertThat(weakSchema.path("type").textValue()).isEqualTo("object");
        assertThat(weakSchema.path("properties").path("limit").path("type").textValue()).isEqualTo("integer");
        assertThat(response.toString()).doesNotContain("generate_mock_paper", "grade_mock_attempt");
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void callsSearchMaterialEvidenceWithOwnershipAndReadsOnly() throws Exception {
        var run = new HarnessRun();
        run.setRunId(RUN_ID);
        run.setUserId(USER_ID);
        run.setMaterialIds("31");
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        when(retriever.retrieve("三次握手", List.of(31L))).thenReturn(List.of(
                new Chunk(UUID.randomUUID(), 31L, ChunkType.BLOCK, 1L, "发送方先发送 SYN。",
                        new Locator(4, null, 1, null, null))));

        JsonNode response = rpc("""
                {"jsonrpc":"2.0","id":"call-1","method":"tools/call",
                 "params":{"name":"search_material_evidence",
                           "arguments":{"runId":"run-1","query":"三次握手"}}}
                """);

        assertThat(response.path("id").textValue()).isEqualTo("call-1");
        JsonNode result = response.path("result");
        assertThat(result.path("isError").booleanValue()).isFalse();
        assertThat(result.path("content").size()).isEqualTo(1);
        assertThat(result.path("content").get(0).path("type").textValue()).isEqualTo("text");
        assertThat(result.path("content").get(0).path("text").textValue())
                .contains("材料 31", "page=4", "发送方先发送 SYN");
        verify(orchestrator).requireOwnedRun(RUN_ID, USER_ID);
        verify(retriever).retrieve("三次握手", List.of(31L));
        verifyNoInteractions(papers, attempts, guard, quota, models, lock, knowledge);
    }

    @Test
    void callsGetWeakPointsAndScopesThemToTheCurrentUser() throws Exception {
        when(knowledge.getKnowledge(USER_ID, null)).thenReturn(new KnowledgeView(30, 4, 2, 0.5, List.of(
                new KnowledgeView.WeakPoint("TCP 三次握手", 2, 2, 0.0,
                        LocalDateTime.of(2026, 12, 1, 12, 0)))));

        JsonNode response = rpc("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call",
                 "params":{"name":"get_weak_points","arguments":{}}}
                """);

        JsonNode result = response.path("result");
        assertThat(result.path("isError").booleanValue()).isFalse();
        assertThat(result.path("content").get(0).path("text").textValue())
                .contains("最近 30 天共作答 4 题", "TCP 三次握手", "错 2/2");
        verify(knowledge).getKnowledge(USER_ID, null);
        verifyNoInteractions(orchestrator, retriever, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void rejectsWriteToolsAndUnknownToolsWithoutExecutingThem() throws Exception {
        JsonNode generate = rpc("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call",
                 "params":{"name":"generate_mock_paper","arguments":{"runId":"run-1"}}}
                """);
        JsonNode grade = rpc("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call",
                 "params":{"name":"grade_mock_attempt","arguments":{"runId":"run-1","paperId":12,"answers":[]}}}
                """);
        JsonNode unknown = rpc("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call",
                 "params":{"name":"delete_everything","arguments":{}}}
                """);

        assertThat(generate.path("error").path("code").intValue()).isEqualTo(-32601);
        assertThat(generate.path("error").path("message").textValue()).contains("只读");
        assertThat(grade.path("error").path("code").intValue()).isEqualTo(-32601);
        assertThat(grade.path("error").path("message").textValue()).contains("只读");
        assertThat(unknown.path("error").path("code").intValue()).isEqualTo(-32601);
        assertThat(unknown.path("error").path("message").textValue()).contains("未知工具");
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void reportsToolFailuresAsIsErrorWithoutLeakingOwnershipDetails() throws Exception {
        when(orchestrator.requireOwnedRun("foreign", USER_ID))
                .thenThrow(new MaterialNotFoundException("fixture restricted run details"));

        JsonNode response = rpc("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call",
                 "params":{"name":"search_material_evidence",
                           "arguments":{"runId":"foreign","query":"三次握手"}}}
                """);

        JsonNode result = response.path("result");
        assertThat(result.path("isError").booleanValue()).isTrue();
        assertThat(result.path("content").get(0).path("text").textValue())
                .isEqualTo("找不到对应的复习笔记或留白卷。")
                .doesNotContain("fixture restricted run details");
        verifyNoInteractions(retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not json",
            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":",
            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/list\"}{}"
    })
    void reportsParseErrorWithNullIdForMalformedJson(String body) throws Exception {
        JsonNode response = rpc(body);

        assertRpcError(response, -32700);
        assertThat(response.path("id").isNull()).isTrue();
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"jsonrpc\":\"2.0\",\"id\":\"invalid\"}",
            "{\"jsonrpc\":\"1.0\",\"id\":\"invalid\",\"method\":\"tools/list\"}",
            "{\"jsonrpc\":2.0,\"id\":\"invalid\",\"method\":\"tools/list\"}"
    })
    void rejectsMissingMethodAndInvalidJsonRpcVersions(String body) throws Exception {
        JsonNode response = rpc(body);

        assertRpcError(response, -32600);
        assertThat(response.path("id").textValue()).isEqualTo("invalid");
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @Test
    void rejectsUnknownMethodAndPreservesRequestId() throws Exception {
        JsonNode response = rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"resources/list\"}");

        assertRpcError(response, -32601);
        assertThat(response.path("id").intValue()).isEqualTo(9);
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":[]}",
            "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{}}",
            """
                {"jsonrpc":"2.0","id":10,"method":"tools/call",
                 "params":{"name":"search_material_evidence","arguments":[]}}
                """
    })
    void rejectsInvalidToolCallParametersAtTheRpcBoundary(String body) throws Exception {
        JsonNode response = rpc(body);

        assertRpcError(response, -32602);
        assertThat(response.path("id").intValue()).isEqualTo(10);
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"query\":123}"})
    void reportsInvalidToolArgumentFieldsAsToolErrors(String arguments) throws Exception {
        JsonNode response = rpc("""
                {"jsonrpc":"2.0","id":11,"method":"tools/call",
                 "params":{"name":"search_material_evidence","arguments":%s}}
                """.formatted(arguments));

        assertThat(response.path("jsonrpc").textValue()).isEqualTo("2.0");
        assertThat(response.path("id").intValue()).isEqualTo(11);
        assertThat(response.has("error")).isFalse();
        assertThat(response.at("/result/isError").booleanValue()).isTrue();
        assertThat(response.at("/result/content/0/text").textValue()).contains("问题或关键词");
        verifyNoInteractions(orchestrator, retriever, knowledge, papers, attempts, guard, quota, models, lock);
    }

    private static void assertRpcError(JsonNode response, int code) {
        assertThat(response.path("jsonrpc").textValue()).isEqualTo("2.0");
        assertThat(response.at("/error/code").intValue()).isEqualTo(code);
        assertThat(response.at("/error/message").textValue()).isNotBlank();
        assertThat(response.has("result")).isFalse();
    }

    private JsonNode rpc(String body) throws Exception {
        String response = mvc.perform(post(MCP_PATH).header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(response);
    }
}
