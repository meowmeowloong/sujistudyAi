package com.sujistudy.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.Config;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelEndpointSecurity;
import com.sun.net.httpserver.HttpServer;
import okhttp3.Dns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EmbeddingClientTest {

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final LlmConfigService configs = mock(LlmConfigService.class);

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void resolvesPersonalThenSystemThenEnvFallback() throws Exception {
        var client = new EmbeddingClient("https://env.example/v1", "env-key", "env-bge", 16, json, http, configs);

        when(configs.get(7L, ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new Config("https://user.example/v1/", "user-bge", "user-key")));
        when(configs.getSystem(ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new Config("https://sys.example", "sys-bge", "sys-key")));
        stubEmbeddingResponses();

        UserContext.set(7L);
        assertThat(client.embed(List.of("测试"))).hasSize(1);

        UserContext.set(8L);
        assertThat(client.embed(List.of("测试"))).hasSize(1);

        when(configs.getSystem(ModelCapability.EMBEDDING)).thenReturn(Optional.empty());
        assertThat(client.embed(List.of("测试"))).hasSize(1);

        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        org.mockito.Mockito.verify(http, org.mockito.Mockito.times(3))
                .send(captor.capture(), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        List<HttpRequest> sent = captor.getAllValues();
        assertThat(sent.get(0).uri().toString()).isEqualTo("https://user.example/v1/embeddings");
        assertThat(sent.get(0).headers().firstValue("Authorization")).contains("Bearer user-key");
        assertThat(sent.get(1).uri().toString()).isEqualTo("https://sys.example/v1/embeddings");
        assertThat(sent.get(1).headers().firstValue("Authorization")).contains("Bearer sys-key");
        assertThat(sent.get(2).uri().toString()).isEqualTo("https://env.example/v1/embeddings");
        assertThat(sent.get(2).headers().firstValue("Authorization")).contains("Bearer env-key");
    }

    @Test
    void throwsRagUnavailableWhenAllThreeLayersAreEmpty() {
        var client = new EmbeddingClient("", "", "", 16, json, http, configs);
        when(configs.get(7L, ModelCapability.EMBEDDING)).thenReturn(Optional.empty());
        when(configs.getSystem(ModelCapability.EMBEDDING)).thenReturn(Optional.empty());
        UserContext.set(7L);

        assertThatThrownBy(() -> client.embed(List.of("测试")))
                .isInstanceOf(RagUnavailableException.class)
                .hasMessage("尚未配置向量嵌入模型");
        verifyNoInteractions(http);
    }

    @Test
    void cloudModeBlocksPrivateEmbeddingEndpointWhileLocalAllowsLoopback() throws Exception {
        var cloudSecurity = new ModelEndpointSecurity(new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"));
        var cloudClient = new EmbeddingClient("", "", "", 16, json, http, configs, cloudSecurity);
        when(configs.get(7L, ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new Config("http://169.254.169.254", "bge-m3", "key")));
        UserContext.set(7L);

        assertThatThrownBy(() -> cloudClient.embed(List.of("测试")))
                .isInstanceOf(RagUnavailableException.class)
                .hasMessageContaining("公网模型地址");
        verifyNoInteractions(http);

        var localSecurity = new ModelEndpointSecurity(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
        var localClient = new EmbeddingClient("", "", "", 16, json, http, configs, localSecurity);
        when(configs.get(7L, ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new Config("http://127.0.0.1:3425", "bge-m3", "key")));
        stubEmbeddingResponses();
        assertThat(localClient.embed(List.of("测试"))).hasSize(1);
    }

    @Test
    void productionOkHttpPathPinsDnsAndBlocksDnsRebindingInCloudMode() throws Exception {
        var resolver = mock(Dns.class);
        when(resolver.lookup("rebind-emb.example"))
                .thenReturn(List.of(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        var cloudSecurity = new ModelEndpointSecurity(
                new AuthConfigService("cloud", "jlu-email", "jlu.edu.cn", "on"), "", resolver);
        var cloudClient = new EmbeddingClient("", "", "", 16, json, configs, cloudSecurity, true);
        when(configs.get(7L, ModelCapability.EMBEDDING))
                .thenReturn(Optional.of(new Config("https://rebind-emb.example", "bge-m3", "key")));
        UserContext.set(7L);

        assertThatThrownBy(() -> cloudClient.embed(List.of("测试")))
                .isInstanceOf(RagUnavailableException.class)
                .hasMessageContaining("公网模型地址");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] resp = "{\"data\":[{\"index\":0,\"embedding\":[0.5,0.6]}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            }
        });
        server.start();
        try {
            var localSecurity = new ModelEndpointSecurity(new AuthConfigService("local", "open", "jlu.edu.cn", "on"));
            var localClient = new EmbeddingClient("", "", "", 16, json, configs, localSecurity, true);
            when(configs.get(7L, ModelCapability.EMBEDDING))
                    .thenReturn(Optional.of(new Config("http://127.0.0.1:" + server.getAddress().getPort(),
                            "bge-m3", "key")));
            List<float[]> vectors = localClient.embed(List.of("测试"));
            assertThat(vectors).hasSize(1);
            assertThat(vectors.get(0)).containsExactly(0.5f, 0.6f);
        } finally {
            server.stop(0);
        }
    }

    @SuppressWarnings("unchecked")
    private void stubEmbeddingResponses() throws Exception {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}");
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
    }
}
