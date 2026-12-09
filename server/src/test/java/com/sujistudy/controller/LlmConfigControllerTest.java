package com.sujistudy.controller;

import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.AllConfigView;
import com.sujistudy.llm.LlmConfigService.ConfigView;
import com.sujistudy.llm.LlmConfigService.SlotsView;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelConnectivityService;
import com.sujistudy.llm.ModelConnectivityService.ConnectivityResult;
import com.sujistudy.llm.ModelConnectivityService.ModelsResult;
import com.sujistudy.llm.ModelEndpointSecurity;
import com.sujistudy.mapper.SystemModelConfigMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import okhttp3.Dns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LlmConfigControllerTest {
    private static final String ROUTE = "/api/me/llm-config";
    private static final String BODY = """
            {"baseUrl":"https://models.example","model":"next"}
            """;
    private final LlmConfigService configs = mock(LlmConfigService.class);
    private final ModelConnectivityService connectivity = mock(ModelConnectivityService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new LlmConfigController(configs, connectivity)).build();

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void getReturnsAllSlotsAndMirrorsChatAtTheTopLevel() throws Exception {
        var chat = new ConfigView(true, "https://chat.example", "chat-model", "abc***7890");
        var asr = new ConfigView(false, null, null, null);
        var ocr = new ConfigView(true, "https://ocr.example", "ocr-model", "xyz***0123");
        var embedding = new ConfigView(true, "https://emb.example", "bge-m3", "emb***4567");
        when(configs.viewAll(7L))
                .thenReturn(new AllConfigView(true, chat.baseUrl(), chat.model(), chat.keyMask(),
                        new SlotsView(chat, asr, ocr, embedding)));

        mvc.perform(get(ROUTE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.baseUrl").value(chat.baseUrl()))
                .andExpect(jsonPath("$.model").value(chat.model()))
                .andExpect(jsonPath("$.keyMask").value(chat.keyMask()))
                .andExpect(jsonPath("$.slots.chat.model").value(chat.model()))
                .andExpect(jsonPath("$.slots.chat.keyMask").value(chat.keyMask()))
                .andExpect(jsonPath("$.slots.asr.configured").value(false))
                .andExpect(jsonPath("$.slots.ocr.model").value(ocr.model()))
                .andExpect(jsonPath("$.slots.ocr.apiKey").doesNotExist())
                .andExpect(jsonPath("$.slots.embedding.configured").value(true))
                .andExpect(jsonPath("$.slots.embedding.model").value("bge-m3"));
    }

    @ParameterizedTest
    @CsvSource({"chat, CHAT", "AsR, ASR", "OCR, OCR", "embedding, EMBEDDING"})
    void savesDeletesAndTestsTheRequestedSlot(String path, ModelCapability capability) throws Exception {
        var empty = new ConfigView(false, null, null, null);
        when(configs.viewAll(7L)).thenReturn(new AllConfigView(false, null, null, null,
                new SlotsView(empty, empty, empty)));
        when(connectivity.test(7L, capability, "https://models.example", "next", null))
                .thenReturn(new ConnectivityResult(true, 11, "连接成功"));

        mvc.perform(put(ROUTE + "/{capability}", path).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slots").exists());
        mvc.perform(post(ROUTE + "/{capability}/test", path).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.latencyMs").value(11))
                .andExpect(jsonPath("$.apiKey").doesNotExist());
        mvc.perform(delete(ROUTE + "/{capability}", path)).andExpect(status().isNoContent());

        verify(configs).save(7L, capability, "https://models.example", "next", null);
        verify(configs).delete(7L, capability);
    }

    @Test
    void legacyRoutesStillUseChat() throws Exception {
        mvc.perform(put(ROUTE).contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isOk());
        mvc.perform(delete(ROUTE)).andExpect(status().isNoContent());

        verify(configs).save(7L, ModelCapability.CHAT, "https://models.example", "next", null);
        verify(configs).viewAll(7L);
        verify(configs).delete(7L, ModelCapability.CHAT);
    }

    @Test
    void invalidCapabilityReturnsBadRequestOnEverySlotRoute() throws Exception {
        mvc.perform(put(ROUTE + "/unknown").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("不支持的模型能力类型"));
        mvc.perform(delete(ROUTE + "/unknown")).andExpect(status().isBadRequest());
        mvc.perform(post(ROUTE + "/unknown/test").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(configs, connectivity);
    }

    @Test
    void cloudModeBlocksSavingPrivateLoopbackMetadataAndUnresolvedAddresses() throws Exception {
        var userMapper = mock(UserLlmConfigMapper.class);
        var sysMapper = mock(SystemModelConfigMapper.class);
        var resolver = mock(Dns.class);
        when(resolver.lookup("unresolved.invalid")).thenThrow(new UnknownHostException());
        var cloudAuth = new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on");
        var security = new ModelEndpointSecurity(cloudAuth, "", resolver);
        var realConfigs = new LlmConfigService(userMapper, sysMapper, "test-encryption-secret", event -> {}, security);
        var realMvc = MockMvcBuilders.standaloneSetup(new LlmConfigController(realConfigs, connectivity)).build();

        for (String blocked : new String[]{
                "http://127.0.0.1:3425",
                "http://169.254.169.254",
                "http://10.0.0.5",
                "https://unresolved.invalid"
        }) {
            realMvc.perform(put(ROUTE + "/chat")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"baseUrl\":\"" + blocked + "\",\"model\":\"m\",\"apiKey\":\"sk-123456\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
            assertThrows(IllegalArgumentException.class,
                    () -> realConfigs.saveSystem(ModelCapability.CHAT, blocked, "m", "sk-123456"));
        }
        verifyNoInteractions(userMapper, sysMapper);
    }

    @Test
    void listModelsDelegatesToConnectivityService() throws Exception {
        when(connectivity.listModels(7L, "https://models.example/v1", "sk-123", "chat"))
                .thenReturn(new ModelsResult(true, List.of("a", "b"), "获取成功（共 2 个模型）"));

        mvc.perform(post(ROUTE + "/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://models.example/v1\",\"apiKey\":\"sk-123\",\"capability\":\"chat\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.models[0]").value("a"))
                .andExpect(jsonPath("$.models[1]").value("b"))
                .andExpect(jsonPath("$.message").value("获取成功（共 2 个模型）"));
    }
}
