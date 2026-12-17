package com.sujistudy.rag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;

final class RagEvalQdrantServer implements AutoCloseable {

    static final String COLLECTION = "rag_eval";
    private static final String QUERY_PATH = "/collections/" + COLLECTION + "/points/query";
    private static final int RRF_K = 2;
    // Qdrant leaves equal RRF scores unordered. Use content to stabilize ties across runs.
    private static final Comparator<ScoredChunk> SCORE_ORDER =
            Comparator.comparingDouble(ScoredChunk::score).reversed().thenComparing(hit -> hit.chunk().text());

    private final HttpServer server;
    private final ObjectMapper json;
    private final List<IndexedChunk> index;
    private final Map<Integer, Double> idf;
    private final int denseSize;
    private final ConcurrentLinkedQueue<QueryTrace> traces = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Exception> protocolFailure = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger denseQueries = new AtomicInteger();
    private final AtomicInteger sparseQueries = new AtomicInteger();
    private final AtomicInteger fusedQueries = new AtomicInteger();

    RagEvalQdrantServer(ObjectMapper json, List<Chunk> corpus, Function<String, float[]> denseEncoder)
            throws IOException {
        this.json = json;
        index = corpus.stream().map(chunk -> new IndexedChunk(chunk, denseEncoder.apply(chunk.text()),
                weights(SparseVectorEncoder.encode(chunk.text())))).toList();
        denseSize = index.get(0).dense().length;
        idf = collectionIdf(index);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    QueryTrace takeTrace(String queryId) {
        checkProtocol();
        QueryTrace trace = traces.poll();
        assertThat(trace).as("%s sent a Qdrant query", queryId).isNotNull();
        assertThat(traces).as("%s sent exactly one Qdrant query", queryId).isEmpty();
        return trace;
    }

    void assertCoverage(int expectedQueries) {
        checkProtocol();
        assertThat(requests.get()).as("HTTP queries").isEqualTo(expectedQueries);
        assertThat(denseQueries.get()).as("dense prefetches").isEqualTo(expectedQueries);
        assertThat(sparseQueries.get()).as("sparse prefetches").isEqualTo(expectedQueries);
        assertThat(fusedQueries.get()).as("RRF fusions").isEqualTo(expectedQueries);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void checkProtocol() {
        Exception failure = protocolFailure.get();
        if (failure != null) {
            throw new AssertionError("Qdrant fixture rejected a production request", failure);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        try {
            ObjectNode response;
            int status;
            try {
                require("POST".equals(exchange.getRequestMethod())
                                && QUERY_PATH.equals(exchange.getRequestURI().getPath())
                                && exchange.getRequestURI().getQuery() == null,
                        "Expected POST " + QUERY_PATH + ", received " + exchange.getRequestURI());
                JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(exchange.getRequestBody());
                response = query(body);
                status = 200;
            } catch (IOException | RuntimeException exception) {
                protocolFailure.compareAndSet(null, exception);
                response = json.createObjectNode();
                response.putObject("status").put("error", exception.getMessage());
                status = 400;
            }
            byte[] bytes = json.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    private ObjectNode query(JsonNode body) {
        require(body.isObject() && body.size() == 4, "Expected prefetch, query, limit and with_payload");
        JsonNode fusion = body.path("query");
        require(fusion.isObject() && fusion.size() == 1 && "rrf".equals(fusion.path("fusion").textValue()),
                "Expected fusion: rrf");
        require(body.path("with_payload").isBoolean() && body.path("with_payload").booleanValue(),
                "Expected payloads for the citation checks");
        int limit = positiveLimit(body.path("limit"));

        JsonNode prefetch = body.path("prefetch");
        require(prefetch.isArray() && prefetch.size() == 2, "Expected two named prefetches");
        int denseOffset = "dense".equals(prefetch.path(0).path("using").textValue()) ? 0 : 1;
        Prefetch dense = readPrefetch(prefetch.path(denseOffset), "dense");
        Prefetch sparse = readPrefetch(prefetch.path(1 - denseOffset), "sparse");

        float[] denseVector = readDense(dense.query());
        double queryNorm = norm(denseVector);
        List<Chunk> denseRanking = search(dense, item -> cosine(denseVector, queryNorm, item), false);
        denseQueries.incrementAndGet();

        SparseVector sparseVector = readSparse(sparse.query());
        Map<Integer, Float> queryWeights = weights(sparseVector);
        Map<Integer, Double> weightedQuery = new HashMap<>();
        queryWeights.forEach((term, weight) -> weightedQuery.put(term, weight * idf.getOrDefault(term, 0.0)));
        List<Chunk> sparseRanking = search(sparse, item -> sparseDot(weightedQuery, item.sparse()), true);
        sparseQueries.incrementAndGet();

        List<ScoredChunk> fused = fuse(denseRanking, sparseRanking, limit);
        fusedQueries.incrementAndGet();
        traces.add(new QueryTrace(new Branch<>(denseVector, dense.materialIds(), dense.limit(), denseRanking),
                new Branch<>(sparseVector, sparse.materialIds(), sparse.limit(), sparseRanking),
                limit, fused.stream().map(ScoredChunk::chunk).toList()));

        ObjectNode response = json.createObjectNode().put("status", "ok");
        ArrayNode points = response.putObject("result").putArray("points");
        fused.forEach(hit -> writeHit(points.addObject(), hit));
        return response;
    }

    private static Prefetch readPrefetch(JsonNode node, String name) {
        require(node.isObject() && node.size() == 4 && name.equals(node.path("using").textValue()),
                "Unexpected " + name + " prefetch shape");
        JsonNode filter = node.path("filter");
        JsonNode conditions = filter.path("must");
        require(filter.isObject() && filter.size() == 1 && conditions.isArray() && conditions.size() == 1,
                "Expected one filter.must condition for " + name);
        JsonNode condition = conditions.path(0);
        JsonNode match = condition.path("match");
        require(condition.isObject() && condition.size() == 2 && "material_id".equals(condition.path("key").textValue())
                        && match.isObject() && match.size() == 1,
                "Expected a material_id match for " + name);
        JsonNode any = match.path("any");
        require(any.isArray() && !any.isEmpty(), "Expected a nonempty material_id match.any for " + name);
        Set<Long> materialIds = new HashSet<>();
        for (JsonNode entry : any) {
            require(entry.isIntegralNumber() && entry.canConvertToLong() && entry.longValue() > 0
                            && materialIds.add(entry.longValue()),
                    "Invalid or duplicate material_id for " + name);
        }
        return new Prefetch(Set.copyOf(materialIds), positiveLimit(node.path("limit")), node.path("query"));
    }

    private float[] readDense(JsonNode node) {
        require(node.isArray() && node.size() == denseSize, "Invalid dense vector dimensions");
        float[] values = new float[denseSize];
        for (int i = 0; i < values.length; i++) {
            values[i] = finiteWeight(node.path(i));
        }
        return values;
    }

    private static SparseVector readSparse(JsonNode node) {
        JsonNode indices = node.path("indices");
        JsonNode values = node.path("values");
        require(node.isObject() && node.size() == 2 && indices.isArray() && values.isArray()
                        && !indices.isEmpty() && indices.size() == values.size(),
                "Invalid sparse vector shape");
        List<Integer> terms = new ArrayList<>();
        List<Float> weights = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < indices.size(); i++) {
            JsonNode term = indices.path(i);
            require(term.isIntegralNumber() && term.canConvertToInt() && term.intValue() >= 0
                            && seen.add(term.intValue()),
                    "Invalid or repeated sparse index");
            terms.add(term.intValue());
            weights.add(finiteWeight(values.path(i)));
        }
        return new SparseVector(terms, weights);
    }

    private static int positiveLimit(JsonNode node) {
        require(node.isIntegralNumber() && node.canConvertToInt() && node.intValue() > 0, "Invalid query limit");
        return node.intValue();
    }

    private static float finiteWeight(JsonNode node) {
        require(node.isNumber() && Float.isFinite(node.floatValue()), "Invalid vector weight");
        return node.floatValue();
    }

    private static void require(boolean passed, String message) {
        if (!passed) {
            throw new IllegalArgumentException(message);
        }
    }

    private List<Chunk> search(Prefetch prefetch, ToDoubleFunction<IndexedChunk> score, boolean requireOverlap) {
        return index.stream()
                .filter(item -> prefetch.materialIds().contains(item.chunk().materialId()))
                .map(item -> new ScoredChunk(item.chunk(), score.applyAsDouble(item)))
                .filter(hit -> !requireOverlap || hit.score() > 0)
                .sorted(SCORE_ORDER).limit(prefetch.limit()).map(ScoredChunk::chunk).toList();
    }

    private static double cosine(float[] query, double queryNorm, IndexedChunk item) {
        double dot = 0;
        for (int i = 0; i < query.length; i++) {
            dot += (double) query[i] * item.dense()[i];
        }
        double denominator = queryNorm * item.denseNorm();
        return denominator == 0 ? 0 : dot / denominator;
    }

    private static double norm(float[] vector) {
        double sum = 0;
        for (float weight : vector) {
            sum += (double) weight * weight;
        }
        return Math.sqrt(sum);
    }

    private static Map<Integer, Float> weights(SparseVector vector) {
        Map<Integer, Float> weights = new HashMap<>();
        for (int i = 0; i < vector.size(); i++) {
            weights.put(vector.indices().get(i), vector.values().get(i));
        }
        return weights;
    }

    private static Map<Integer, Double> collectionIdf(List<IndexedChunk> index) {
        Map<Integer, Integer> frequencies = new HashMap<>();
        index.forEach(item -> item.sparse().keySet().forEach(term -> frequencies.merge(term, 1, Integer::sum)));
        Map<Integer, Double> idf = new HashMap<>();
        frequencies.forEach((term, df) -> idf.put(term, Math.log1p((index.size() - df + 0.5) / (df + 0.5))));
        return idf;
    }

    private static double sparseDot(Map<Integer, Double> query, Map<Integer, Float> document) {
        double score = 0;
        for (Map.Entry<Integer, Double> term : query.entrySet()) {
            score += term.getValue() * document.getOrDefault(term.getKey(), 0.0f);
        }
        return score;
    }

    private static List<ScoredChunk> fuse(List<Chunk> dense, List<Chunk> sparse, int limit) {
        Map<Chunk, Float> totals = new HashMap<>();
        for (List<Chunk> ranking : List.of(dense, sparse)) {
            for (int rank = 0; rank < ranking.size(); rank++) {
                totals.merge(ranking.get(rank), 1.0f / (RRF_K + rank), Float::sum);
            }
        }
        return totals.entrySet().stream().map(entry -> new ScoredChunk(entry.getKey(), entry.getValue()))
                .sorted(SCORE_ORDER).limit(limit).toList();
    }

    private static void writeHit(ObjectNode point, ScoredChunk hit) {
        Chunk chunk = hit.chunk();
        Chunk.Locator locator = chunk.locator();
        point.put("id", chunk.id().toString()).put("score", hit.score());
        point.putObject("payload").put("material_id", chunk.materialId())
                .put("chunk_type", chunk.chunkType().name()).put("source_id", chunk.sourceId()).put("text", chunk.text())
                .put("page_no", locator.pageNo()).put("slide_no", locator.slideNo()).put("block_index", locator.blockIndex())
                .put("start_ms", locator.startMs()).put("end_ms", locator.endMs());
    }

    record QueryTrace(Branch<float[]> dense, Branch<SparseVector> sparse, int limit, List<Chunk> rrf) {
    }

    record Branch<T>(T vector, Set<Long> materialIds, int limit, List<Chunk> ranking) {
    }

    private record Prefetch(Set<Long> materialIds, int limit, JsonNode query) {
    }

    private record IndexedChunk(Chunk chunk, float[] dense, double denseNorm, Map<Integer, Float> sparse) {
        IndexedChunk(Chunk chunk, float[] dense, Map<Integer, Float> sparse) {
            this(chunk, dense, norm(dense), sparse);
        }
    }

    private record ScoredChunk(Chunk chunk, double score) {
    }
}
