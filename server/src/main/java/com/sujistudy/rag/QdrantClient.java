package com.sujistudy.rag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
@Profile("!desktop")
public class QdrantClient implements VectorIndexStore {

    private static final int VECTOR_SIZE = 1024;
    private static final int UPSERT_BATCH_SIZE = 128;
    private static final String DENSE_VECTOR = "dense";
    private static final String SPARSE_VECTOR = "sparse";
    private static final Duration CONNECTION_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final String collectionUrl;
    private final ObjectMapper json;
    private final HttpClient http;

    @Autowired
    public QdrantClient(@Value("${SUJISTUDY_QDRANT_URL:http://127.0.0.1:6333}") String baseUrl,
                        @Value("${SUJISTUDY_QDRANT_COLLECTION:sujistudy_chunks_hybrid}") String collectionName,
                        ObjectMapper json) {
        this(baseUrl, collectionName, json, HttpClient.newBuilder().connectTimeout(CONNECTION_TIMEOUT).build());
    }

    QdrantClient(String baseUrl, String collectionName, ObjectMapper json, HttpClient http) {
        this.collectionUrl = baseUrl.replaceFirst("/+$", "") + "/collections/"
                + UriUtils.encodePathSegment(collectionName, StandardCharsets.UTF_8);
        this.json = json;
        this.http = http;
    }

    @Override
    public synchronized void ensureCollection() {
        HttpResponse<String> response = send("GET", "", null);
        if (response.statusCode() != 404) {
            requireSuccess(response);
            return;
        }
        ObjectNode body = json.createObjectNode();
        body.putObject("vectors").putObject(DENSE_VECTOR)
                .put("size", VECTOR_SIZE).put("distance", "Cosine");
        body.putObject("sparse_vectors").putObject(SPARSE_VECTOR).put("modifier", "idf");
        requireSuccess(send("PUT", "", body));
    }

    @Override
    public void upsert(List<Chunk> chunks, List<float[]> vectors) {
        List<SparseVector> sparseVectors = chunks.stream()
                .map(chunk -> SparseVectorEncoder.encode(chunk.text()))
                .toList();
        upsert(chunks, vectors, sparseVectors);
    }

    @Override
    public void upsert(List<Chunk> chunks, List<float[]> vectors, List<SparseVector> sparseVectors) {
        if (chunks.size() != vectors.size()) {
            throw new RagUnavailableException("Qdrant 写入的片段数量和向量数量不一致");
        }
        if (chunks.size() != sparseVectors.size()) {
            throw new RagUnavailableException("Qdrant 写入的片段数量和稀疏向量数量不一致");
        }

        for (int start = 0; start < chunks.size();) {
            // Qdrant 默认将单请求限制在 32 MiB。
            int end = start + Math.min(UPSERT_BATCH_SIZE, chunks.size() - start);
            ObjectNode body = json.createObjectNode();
            ArrayNode points = body.putArray("points");
            for (int i = start; i < end; i++) {
                Chunk chunk = chunks.get(i);
                ObjectNode point = points.addObject().put("id", chunk.id().toString());
                point.set("vector", namedVector(vectors.get(i), sparseVectors.get(i)));
                writePayload(point.putObject("payload"), chunk);
            }
            requireSuccess(send("PUT", "/points?wait=true", body));
            start = end;
        }
    }

    @Override
    public List<SearchHit> search(float[] vector, List<Long> materialIds, int limit) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        Set<Long> allowed = Set.copyOf(materialIds);
        ObjectNode body = json.createObjectNode().put("limit", limit).put("with_payload", true);
        body.set("vector", json.valueToTree(vector));
        ArrayNode any = materialMatch(body).putArray("any");
        materialIds.forEach(any::add);

        HttpResponse<String> response = send("POST", "/points/search", body);
        requireSuccess(response);
        try {
            JsonNode result = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body()).path("result");
            if (!result.isArray()) {
                throw new IllegalArgumentException("缺少 Qdrant 搜索结果");
            }
            List<SearchHit> hits = new ArrayList<>();
            for (JsonNode hit : result) {
                JsonNode payload = hit.path("payload");
                JsonNode materialId = payload.path("material_id");
                if (materialId.isIntegralNumber() && materialId.canConvertToLong()
                        && allowed.contains(materialId.longValue())) {
                    hits.add(readHit(hit, payload, materialId.longValue()));
                }
            }
            return hits;
        } catch (IOException | RuntimeException exception) {
            throw new RagUnavailableException("Qdrant 搜索响应解析失败");
        }
    }

    @Override
    public List<SearchHit> queryHybrid(float[] denseVector, SparseVector sparseVector, List<Long> materialIds,
                                        int prefetchLimit, int limit) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        List<Long> scope = materialIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (scope.isEmpty()) {
            return List.of();
        }
        Set<Long> allowed = Set.copyOf(scope);
        ObjectNode body = json.createObjectNode();
        ArrayNode prefetch = body.putArray("prefetch");

        ObjectNode dense = prefetch.addObject();
        dense.set("query", json.valueToTree(denseVector));
        dense.put("using", DENSE_VECTOR);
        dense.put("limit", prefetchLimit);
        ArrayNode denseScope = materialMatch(dense).putArray("any");
        scope.forEach(denseScope::add);

        ObjectNode sparse = prefetch.addObject();
        ObjectNode sparseQuery = sparse.putObject("query");
        ArrayNode indices = sparseQuery.putArray("indices");
        ArrayNode values = sparseQuery.putArray("values");
        if (sparseVector != null) {
            sparseVector.indices().forEach(indices::add);
            sparseVector.values().forEach(values::add);
        }
        sparse.put("using", SPARSE_VECTOR);
        sparse.put("limit", prefetchLimit);
        ArrayNode sparseScope = materialMatch(sparse).putArray("any");
        scope.forEach(sparseScope::add);

        body.putObject("query").put("fusion", "rrf");
        body.put("limit", limit);
        body.put("with_payload", true);

        HttpResponse<String> response = send("POST", "/points/query", body);
        requireSuccess(response);
        try {
            JsonNode result = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body()).path("result");
            JsonNode points = result.isObject() ? result.path("points") : result;
            if (!points.isArray()) {
                throw new IllegalArgumentException("缺少 Qdrant 混合查询结果");
            }
            List<SearchHit> hits = new ArrayList<>();
            for (JsonNode hit : points) {
                JsonNode payload = hit.path("payload");
                JsonNode materialId = payload.path("material_id");
                if (materialId.isIntegralNumber() && materialId.canConvertToLong()
                        && allowed.contains(materialId.longValue())) {
                    hits.add(readHit(hit, payload, materialId.longValue()));
                }
            }
            return hits;
        } catch (IOException | RuntimeException exception) {
            throw new RagUnavailableException("Qdrant 混合查询响应解析失败");
        }
    }

    @Override
    public void deleteByMaterial(long materialId) {
        ObjectNode body = json.createObjectNode();
        materialMatch(body).put("value", materialId);
        requireSuccess(send("POST", "/points/delete?wait=true", body));
    }

    private static ObjectNode materialMatch(ObjectNode body) {
        return body.putObject("filter").putArray("must").addObject()
                .put("key", "material_id").putObject("match");
    }

    private ObjectNode namedVector(float[] denseVector, SparseVector sparseVector) {
        ObjectNode vector = json.createObjectNode();
        vector.set(DENSE_VECTOR, json.valueToTree(denseVector));
        ObjectNode sparse = vector.putObject(SPARSE_VECTOR);
        ArrayNode indices = sparse.putArray("indices");
        ArrayNode values = sparse.putArray("values");
        SparseVector safeSparse = sparseVector == null ? SparseVector.empty() : sparseVector;
        safeSparse.indices().forEach(indices::add);
        safeSparse.values().forEach(values::add);
        return vector;
    }

    private static void writePayload(ObjectNode payload, Chunk chunk) {
        Locator locator = chunk.locator();
        payload.put("material_id", chunk.materialId())
                .put("chunk_type", chunk.chunkType().name())
                .put("source_id", chunk.sourceId())
                .put("text", chunk.text())
                .put("page_no", locator.pageNo())
                .put("slide_no", locator.slideNo())
                .put("block_index", locator.blockIndex())
                .put("start_ms", locator.startMs())
                .put("end_ms", locator.endMs());
    }

    private static SearchHit readHit(JsonNode hit, JsonNode payload, long materialId) {
        JsonNode score = hit.path("score");
        JsonNode text = payload.path("text");
        if (!score.isNumber() || !Double.isFinite(score.doubleValue()) || !text.isTextual()) {
            throw new IllegalArgumentException("Qdrant 搜索结果缺少有效分数或文本");
        }
        Locator locator = new Locator(nullableInt(payload, "page_no"), nullableInt(payload, "slide_no"),
                nullableInt(payload, "block_index"), nullableLong(payload, "start_ms"), nullableLong(payload, "end_ms"));
        Chunk chunk = new Chunk(UUID.fromString(hit.path("id").asText()), materialId,
                ChunkType.valueOf(payload.path("chunk_type").asText()), longValue(payload.path("source_id")),
                text.textValue(), locator);
        return new SearchHit(chunk, score.doubleValue());
    }

    private static Integer nullableInt(JsonNode parent, String key) {
        Long value = nullableLong(parent, key);
        return value == null ? null : Math.toIntExact(value);
    }

    private static Long nullableLong(JsonNode parent, String key) {
        JsonNode value = parent.path(key);
        return value.isMissingNode() || value.isNull() ? null : longValue(value);
    }

    private static long longValue(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalArgumentException("Qdrant 编号或位置字段无效");
        }
        return value.longValue();
    }

    private HttpResponse<String> send(String method, String path, ObjectNode body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(collectionUrl + path)).timeout(REQUEST_TIMEOUT);
            HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.noBody();
            if (body != null) {
                request.header("Content-Type", "application/json");
                publisher = HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8);
            }
            return http.send(request.method(method, publisher).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new RagUnavailableException("Qdrant 请求被中断", exception);
        } catch (IOException | IllegalArgumentException exception) {
            throw new RagUnavailableException("Qdrant 请求失败", exception);
        }
    }

    private static void requireSuccess(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new RagUnavailableException("Qdrant 请求失败，HTTP " + status);
        }
    }

    public record SearchHit(Chunk chunk, double score) {
    }
}
