package com.sujistudy.supplement;

import com.sujistudy.supplement.SearchProvider.SearchSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DeepSeekSearchProviderTest {
    private static final String ENDPOINT = "https://search.example/v1/responses";
    private static final String MODEL = "fixture/search-model";

    private MockRestServiceServer server;
    private DeepSeekSearchProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new DeepSeekSearchProvider("https://search.example/v1/", "fixture-search-key", MODEL, builder);
    }

    @Test
    void requestsConfiguredResponsesModelAndReadsOrderedToolSources() {
        server.expect(requestTo(ENDPOINT))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fixture-search-key"))
                .andExpect(jsonPath("$.model").value(MODEL))
                .andExpect(jsonPath("$.tools[0].type").value("web_search"))
                .andExpect(jsonPath("$.input").value(containsString("TCP 三次握手")))
                .andRespond(withSuccess("""
                        {"status":"completed","output":[
                          {"type":"web_search_call","action":{"sources":[
                            "https://example.org/one",
                            {"url":"https://example.org/two","title":"握手流程"},
                            {"url":"https://example.org/one","title":"重复来源"},
                            {"url":"javascript:alert(1)","title":"无效链接"},
                            {"url":"https://user:example@example.org/private","title":"含凭据的链接"},
                            {"url":"file:///private"}
                          ]}},
                          {"type":"web_search_call","action":{"sources":[
                            {"url":"http://example.net/three"}
                          ]}},
                          {"type":"message","content":[
                            {"type":"output_text","text":"建立连接需要三次握手。",
                             "annotations":[{"url":"https://example.org/unverified"}]},
                            {"type":"output_text","text":"初始序列号在握手时交换。"}
                          ]}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        var result = provider.search("TCP 三次握手");

        assertThat(result.summary()).isEqualTo("建立连接需要三次握手。\n初始序列号在握手时交换。");
        assertThat(result.sources()).containsExactly(
                new SearchSource("https://example.org/one", "https://example.org/one"),
                new SearchSource("握手流程", "https://example.org/two"),
                new SearchSource("http://example.net/three", "http://example.net/three"));
        server.verify();
    }

    @Test
    void doesNotTreatModelAnnotationsAsSources() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("""
                {"output":[{"type":"message","content":[{"type":"output_text","text":"摘要",
                  "annotations":[{"type":"url_citation","url":"https://example.org/unverified"}]}]}]}
                """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.search("检索主题"))
                .isInstanceOf(SupplementException.class)
                .hasMessage("联网检索未找到可用来源，请重试。");
        server.verify();
    }

    @Test
    void translatesProviderErrorsToReadableMessage() {
        server.expect(requestTo(ENDPOINT))
                .andRespond(withServerError().body("private provider error details"));

        assertThatThrownBy(() -> provider.search("检索主题"))
                .isInstanceOf(SupplementException.class)
                .hasMessage("联网检索服务请求失败，请重试。");
        server.verify();
    }

    @Test
    void allowsColdStartWithoutEnvConfigAndReportsFriendlyErrorOnSearch() {
        var unconfigured = new DeepSeekSearchProvider("", "", "");
        assertThatThrownBy(() -> unconfigured.search("检索主题"))
                .isInstanceOf(SupplementException.class)
                .hasMessageContaining("尚未配置联网检索模型");
    }
}
