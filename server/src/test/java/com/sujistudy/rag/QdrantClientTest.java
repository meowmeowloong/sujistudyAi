package com.sujistudy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.QdrantClient.SearchHit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QdrantClientTest {

    private final HttpClient http = mock(HttpClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final QdrantClient client = new QdrantClient("http://localhost:6333/", "test_chunks", json, http);

    @Test
    void createsCosineCollectionWhenMissing() throws Exception {
        respond(response(404, "{}"), response(201, "{}"));

        client.ensureCollection();

        List<HttpRequest> sent = requests(2);
        assertThat(sent).extracting(HttpRequest::method).containsExactly("GET", "PUT");
        assertThat(sent).allSatisfy(request -> {
            assertThat(request.uri().toString()).isEqualTo("http://localhost:6333/collections/test_chunks");
            assertThat(request.timeout()).contains(Duration.ofSeconds(30));
        });
        JsonNode vectors = body(sent.get(1)).path("vectors");
        assertThat(vectors.path("size").intValue()).isEqualTo(1024);
        assertThat(vectors.path("distance").textValue()).isEqualTo("Cosine");
    }

    @Test
    void keepsAnExistingCollection() throws Exception {
        respond(response(200, "{}"));

        client.ensureCollection();

        assertThat(requests(1).get(0).method()).isEqualTo("GET");
    }

    @Test
    void upsertsPointIdsVectorsAndSourceLocatorsWithWait() throws Exception {
        respond(response(200, "{}"));
        Chunk block = new Chunk(new UUID(0L, 1L), 12L, ChunkType.BLOCK, 31L, "网络协议",
                new Locator(null, 2, 7, null, null));
        Chunk segment = new Chunk(new UUID(0L, 2L), 12L, ChunkType.SEGMENT, 60L, "语音段",
                new Locator(null, null, null, 1_500L, 3_500L));

        client.upsert(List.of(block, segment), List.of(new float[]{0.5f, -0.25f}, new float[]{0.75f, 0.125f}));

        HttpRequest request = requests(1).get(0);
        assertThat(request.method()).isEqualTo("PUT");
        assertThat(request.uri().getPath()).isEqualTo("/collections/test_chunks/points");
        assertThat(request.uri().getQuery()).isEqualTo("wait=true");
        JsonNode points = body(request).path("points");
        assertThat(points.size()).isEqualTo(2);
        assertThat(points.at("/0/id").textValue()).isEqualTo(block.id().toString());
        assertThat(points.at("/0/vector")).isEqualTo(json.readTree("[0.5,-0.25]"));
        assertThat(points.at("/0/payload")).isEqualTo(json.readTree("""
                {"material_id":12,"chunk_type":"BLOCK","source_id":31,"text":"网络协议",
                 "page_no":null,"slide_no":2,"block_index":7,"start_ms":null,"end_ms":null}
                """));
        assertThat(points.at("/1/id").textValue()).isEqualTo(segment.id().toString());
        assertThat(points.at("/1/vector")).isEqualTo(json.readTree("[0.75,0.125]"));
        assertThat(points.at("/1/payload")).isEqualTo(json.readTree("""
                {"material_id":12,"chunk_type":"SEGMENT","source_id":60,"text":"语音段",
                 "page_no":null,"slide_no":null,"block_index":null,"start_ms":1500,"end_ms":3500}
                """));
    }

    @Test
    void upsertsLargeIndexesInBoundedBatches() throws Exception {
        respond(response(200, "{}"));
        List<Chunk> chunks = IntStream.range(0, 130)
                .mapToObj(i -> new Chunk(new UUID(0L, i + 1L), 12L, ChunkType.BLOCK, i + 1L, "文档块",
                        new Locator(1, null, i, null, null)))
                .toList();
        List<float[]> vectors = IntStream.range(0, 130)
                .mapToObj(i -> new float[]{i / 256.0f})
                .toList();

        client.upsert(chunks, vectors);

        List<HttpRequest> sent = requests(2);
        assertThat(sent).allSatisfy(request -> {
            assertThat(request.method()).isEqualTo("PUT");
            assertThat(request.uri().getPath()).isEqualTo("/collections/test_chunks/points");
            assertThat(request.uri().getQuery()).isEqualTo("wait=true");
        });
        JsonNode first = body(sent.get(0)).path("points");
        JsonNode second = body(sent.get(1)).path("points");
        assertThat(first.size()).isEqualTo(128);
        assertThat(second.size()).isEqualTo(2);
        assertThat(first.at("/127/id").textValue()).isEqualTo(chunks.get(127).id().toString());
        assertThat(first.at("/127/vector/0").floatValue()).isEqualTo(vectors.get(127)[0]);
        assertThat(second.at("/0/id").textValue()).isEqualTo(chunks.get(128).id().toString());
        assertThat(second.at("/0/vector/0").floatValue()).isEqualTo(vectors.get(128)[0]);
    }

    @Test
    void filtersSearchByMaterialAndReadsOnlyAuthorizedPayloads() throws Exception {
        Chunk authorized = new Chunk(new UUID(0L, 2L), 42L, ChunkType.SEGMENT, 19L, "语音段",
                new Locator(null, null, null, 150L, 200L));
        respond(response(200, """
                {"result":[
                  {"id":"%s","score":0.8,"payload":{"material_id":42,"chunk_type":"SEGMENT",
                   "source_id":19,"text":"语音段","page_no":null,"start_ms":150,"end_ms":200}},
                  {"score":0.99,"payload":{"material_id":99}},
                  {"score":0.99,"payload":{"material_id":[42]}},
                  {"score":0.99,"payload":{"material_id":"42"}}
                ]}
                """.formatted(authorized.id())));

        assertThat(client.search(new float[]{0.5f}, List.of(12L, 42L), 20))
                .containsExactly(new SearchHit(authorized, 0.8));

        HttpRequest request = requests(1).get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri().getPath()).isEqualTo("/collections/test_chunks/points/search");
        assertThat(body(request)).isEqualTo(json.readTree("""
                {"vector":[0.5],"filter":{"must":[{"key":"material_id","match":{"any":[12,42]}}]},
                 "with_payload":true,"limit":20}
                """));
    }

    @Test
    void emptySearchScopeDoesNotMakeARequest() {
        assertThat(client.search(new float[]{0.5f}, List.of(), 20)).isEmpty();
        verifyNoInteractions(http);
    }

    @Test
    void deletesByMaterialAndWaitsForCompletion() throws Exception {
        respond(response(200, "{}"));

        client.deleteByMaterial(42L);

        HttpRequest request = requests(1).get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri().getPath()).isEqualTo("/collections/test_chunks/points/delete");
        assertThat(request.uri().getQuery()).isEqualTo("wait=true");
        assertThat(body(request)).isEqualTo(json.readTree("""
                {"filter":{"must":[{"key":"material_id","match":{"value":42}}]}}
                """));
    }

    @Test
    void mapsNonSuccessStatusAndMalformedSearchResponsesToRagUnavailable() throws Exception {
        respond(response(503, "{}"), response(200, "{\"result\":{}}"));

        assertThatThrownBy(client::ensureCollection)
                .isInstanceOf(RagUnavailableException.class)
                .hasMessageContaining("503");
        assertThatThrownBy(() -> client.search(new float[]{0.5f}, List.of(42L), 20))
                .isInstanceOf(RagUnavailableException.class);
        assertThat(requests(2)).extracting(HttpRequest::method).containsExactly("GET", "POST");
    }

    @Test
    void embedsBoundedBatchesAndRestoresTheInputOrderFromResponseIndices() throws Exception {
        EmbeddingClient embedding = new EmbeddingClient("http://localhost:3425/v1/", "test-api-key",
                "siliconflow/BAAI/bge-m3", 2, json, http);
        respond(response(200, """
                {"data":[{"index":1,"embedding":[0.5]},{"index":0,"embedding":[0.25]}]}
                """), response(200, """
                {"data":[{"index":0,"embedding":[0.75]}]}
                """));

        List<float[]> vectors = embedding.embed(List.of("甲", "乙", "丙"));

        assertThat(vectors).hasSize(3);
        assertThat(vectors.get(0)).containsExactly(0.25f);
        assertThat(vectors.get(1)).containsExactly(0.5f);
        assertThat(vectors.get(2)).containsExactly(0.75f);
        List<HttpRequest> sent = requests(2);
        assertThat(sent).allSatisfy(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.uri().getPath()).isEqualTo("/v1/embeddings");
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer test-api-key");
        });
        assertThat(body(sent.get(0))).isEqualTo(json.readTree("""
                {"model":"siliconflow/BAAI/bge-m3","input":["甲","乙"]}
                """));
        assertThat(body(sent.get(1)).path("input")).isEqualTo(json.readTree("[\"丙\"]"));
    }

    @Test
    void rejectsAnEmbeddingResponseThatRepeatsAnIndex() throws Exception {
        EmbeddingClient embedding = new EmbeddingClient("http://localhost:3425", "test-api-key",
                "siliconflow/BAAI/bge-m3", 2, json, http);
        respond(response(200, """
                {"data":[{"index":0,"embedding":[0.5]},{"index":0,"embedding":[0.25]}]}
                """));

        assertThatThrownBy(() -> embedding.embed(List.of("甲", "乙")))
                .isInstanceOf(RagUnavailableException.class);
    }

    @SafeVarargs
    private final void respond(HttpResponse<String> first, HttpResponse<String>... rest) throws Exception {
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(first, rest);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }

    private List<HttpRequest> requests(int count) throws Exception {
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(count)).send(captor.capture(), any());
        return captor.getAllValues();
    }

    private JsonNode body(HttpRequest request) throws Exception {
        HttpResponse.BodySubscriber<String> reader = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                reader.onSubscribe(subscription);
            }

            @Override
            public void onNext(ByteBuffer item) {
                reader.onNext(List.of(item));
            }

            @Override
            public void onError(Throwable throwable) {
                reader.onError(throwable);
            }

            @Override
            public void onComplete() {
                reader.onComplete();
            }
        });
        return json.readTree(reader.getBody().toCompletableFuture().join());
    }
}
