package com.sujistudy.a2a;

import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class A2aJsonRpcControllerTest {
    private static final String KEY = "test-key";
    private static final String MESSAGE = """
            {"role":"ROLE_USER","parts":[{"text":"生成复习笔记"}],"metadata":{"materialIds":[16]}}
            """;
    private static final TaskView TASK = new TaskView("task-1", "context-1",
            new TaskView.Status("TASK_STATE_SUBMITTED", "2026-11-27T01:02:03.004Z", null), null, null);

    private final A2aTaskService tasks = mock(A2aTaskService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new A2aJsonRpcController(tasks, KEY))
            .addFilters(new AuthFilter(new TokenService("test-jwt-secret", 1)))
            .build();

    @Test
    void rejectsRequestsWhenConfiguredKeyIsBlank() throws Exception {
        var unconfiguredMvc = MockMvcBuilders.standaloneSetup(new A2aJsonRpcController(tasks, " "))
                .addFilters(new AuthFilter(new TokenService("test-jwt-secret", 1)))
                .build();
        unconfiguredMvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON)
                        .header("X-API-Key", " ").header("A2A-Version", "1.0")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"GetTask\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
        verifyNoInteractions(tasks);
    }

    @Test
    void authenticatesBeforeCheckingVersionOrBody() throws Exception {
        mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
        verifyNoInteractions(tasks);
    }

    @Test
    void rejectsUnsupportedVersionAndEchoesId() throws Exception {
        mvc.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON)
                        .header("X-API-Key", KEY).header("A2A-Version", "0.3")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"GetTask\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(17))
                .andExpect(jsonPath("$.error.code").value(-32009))
                .andExpect(jsonPath("$.error.message").value("仅支持 A2A 1.0"))
                .andExpect(jsonPath("$.error.data[0]['@type']").value("type.googleapis.com/google.rpc.ErrorInfo"))
                .andExpect(jsonPath("$.error.data[0].reason").value("VERSION_NOT_SUPPORTED"))
                .andExpect(jsonPath("$.error.data[0].domain").value("a2a-protocol.org"));
    }

    @Test
    void rejectsUnknownMethod() throws Exception {
        rpcError(call("getTask", "{}"), -32601).andExpect(jsonPath("$.id").value("rpc-1"));
    }

    @Test
    void rejectsArray() throws Exception {
        rpcError("[]", -32600).andExpect(content().json("{\"id\":null}"));
    }

    @Test
    void rejectsInvalidJson() throws Exception {
        rpcError("{", -32700).andExpect(content().json("{\"id\":null}"));
    }

    @Test
    void getsTask() throws Exception {
        when(tasks.get("task-1", null)).thenReturn(TASK);
        mvc.perform(rpc(call("GetTask", "{\"id\":\"task-1\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value("rpc-1"))
                .andExpect(jsonPath("$.result.id").value("task-1"))
                .andExpect(jsonPath("$.result.contextId").value("context-1"))
                .andExpect(jsonPath("$.result.status.state").value("TASK_STATE_SUBMITTED"))
                .andExpect(jsonPath("$.result.history").doesNotExist());
    }

    @Test
    void rejectsUrlPartBeforeSubmitting() throws Exception {
        rpcError(call("SendMessage", """
                {"message":{"role":"ROLE_USER","parts":[{"url":"https://example.test/file"}],
                            "metadata":{"materialIds":[16]}}}
                """), -32005).andExpect(jsonPath("$.error.message").value("不支持文件类型入参"));
        verifyNoInteractions(tasks);
    }

    @Test
    void sendsMessageReturnsTaskSynchronously() throws Exception {
        when(tasks.submit(any(JsonNode.class), eq("exam-prep-pack"))).thenReturn(TASK);
        mvc.perform(rpc(call("SendMessage", "{\"message\":" + MESSAGE + "}")))
                .andExpect(status().isOk())
                .andExpect(request().asyncNotStarted())
                .andExpect(jsonPath("$.result.task.id").value("task-1"));
    }

    @Test
    void rejectsNonBooleanReturnImmediatelyWithoutSubmitting() throws Exception {
        rpcError(call("SendMessage", """
                {"message":%s,"configuration":{"returnImmediately":"yes"}}
                """.formatted(MESSAGE)), -32602);
        verifyNoInteractions(tasks);
    }

    @Test
    void sendsTaskSnapshotInSseWithSubscriptionId() throws Exception {
        doAnswer(invocation -> {
            SseEmitter emitter = invocation.getArgument(1);
            JsonNode id = invocation.getArgument(2);
            new A2aTaskEventBus().send(new A2aTaskEventBus.Subscriber(emitter, id), TASK);
            emitter.complete();
            return null;
        }).when(tasks).subscribe(eq("task-1"), any(SseEmitter.class), any(JsonNode.class));
        MvcResult pending = mvc.perform(rpc(call("SubscribeToTask", "{\"id\":\"task-1\"}"))
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("data:{\"jsonrpc\":\"2.0\",\"id\":\"rpc-1\",\"result\":")));
    }

    private org.springframework.test.web.servlet.ResultActions rpcError(String body, int code) throws Exception {
        return mvc.perform(rpc(body)).andExpect(status().isOk()).andExpect(jsonPath("$.error.code").value(code));
    }

    private static MockHttpServletRequestBuilder rpc(String body) {
        return post("/a2a").contentType(MediaType.APPLICATION_JSON)
                .header("X-API-Key", KEY).header("A2A-Version", "1.0").content(body);
    }

    private static String call(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"rpc-1\",\"method\":\"" + method + "\",\"params\":" + params + "}";
    }
}
