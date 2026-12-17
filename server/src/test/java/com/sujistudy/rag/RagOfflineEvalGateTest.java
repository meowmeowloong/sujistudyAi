package com.sujistudy.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.RagEvalQdrantServer.QueryTrace;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class RagOfflineEvalGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CANDIDATE_LIMIT = 20;
    private static final int TOP_K = 5;
    private static final String SHORT_EXAM = "short_exam";
    private static final String CROSS_SCOPE = "cross_scope_guard";
    private static final List<String> SLICES = List.of(
            "long_lecture", SHORT_EXAM, "rare_term_formula", "slide_video", CROSS_SCOPE);

    private static final int VECTOR_SIZE = 1024;
    private static final float SURFACE_WEIGHT = 1.3f;
    private static final List<String[]> TOPIC_ALIASES = Stream.of(
            "传输层|可靠传输|字节流|报文段|序号空间|滑动窗口|发送窗口",
            "流量控制|接收窗口|通告窗口|可用缓冲|接收缓冲|缓存空间|零窗口|探测报文",
            "拥塞控制|拥塞窗口|慢启动|拥塞避免|快恢复|快速恢复|慢开始|拥塞阈值|网络拥塞",
            "超时|重传|往返|计时器|确认报文|累计确认|选择确认|选择重传|重复确认|丢包",
            "网络层|路由|转发|网关|下一跳|静态路由|路由表",
            "前缀|网络掩码|子网|地址块|路由聚合|路由汇总|地址归并",
            "数据链路|以太网|局域网|同网段|广播域|交换机|接口|端口",
            "地址解析|邻居缓存|硬件地址|物理地址|地址映射|广播请求|免费通告",
            "虚拟局域网|生成树|链路环路|标签|广播风暴|泛洪|干道|环路",
            "碰撞|冲突检测|争用|最小帧|传播时延|传播延迟|共享信道",
            "循环冗余|生成多项式|模二除法|异或|余数|检错|帧校验|校验码",
            "死锁|安全序列|安全状态|最大需求|剩余需求|可用资源|资源分配|银行家",
            "并发|阻塞|唤醒|互斥|信号量|临界区|生产者|消费者|同步",
            "调度|就绪队列|时间片|进程切换|抢占|轮转|等待时间|响应时间",
            "派生进程|子进程|父进程|写时复制|写保护|共享物理页|共享页|只读映射",
            "虚拟内存|页表|地址翻译|地址转换|快表|物理页|访问内存|命中率",
            "缺页|页面置换|页框|工作集|驻留集|访问位|局部性|抖动",
            "文件系统|索引节点|索引结点|目录项|直接块|间接块|数据块|块指针",
            "索引|索引列|搜索树|平衡树|叶子|内节点|树高|区间扫描|范围查询",
            "主键|覆盖索引|二级索引|联合索引|索引覆盖|回表|聚簇|范围扫描",
            "事务|提交|回滚|读视图|可见性|并发控制|版本链|快照|一致性读",
            "隔离级别|可重复读|串行化|写偏差|写偏斜|写冲突|幻读|读写依赖|当前读",
            "日志|持久化|恢复|脏页|刷盘|日志记录|重做|撤销|检查点",
            "关系模式|范式|函数依赖|候选键|无损分解|属性闭包|依赖保持|规范化",
            "实体|关系模型|基数|外键|中间表|多对多|联系|建模",
            "外连接|左连接|空值扩展|空值补齐|保留行|匹配行|空行|空记录",
            "筛选|过滤|分组|聚合|计数|分组条件|匹配条件|行级条件|查询结果"
    ).map(aliases -> aliases.split("\\|")).toList();

    @Test
    void hybridRetrievalImprovesRankingAndPreservesCitationScope() throws IOException {
        Corpus corpus = loadCorpus();
        List<Chunk> chunks = corpus.chunks().stream().map(FixtureChunk::toChunk).toList();
        validateCorpus(corpus, chunks);
        Map<UUID, Chunk> truth = chunks.stream()
                .collect(Collectors.toUnmodifiableMap(Chunk::id, Function.identity()));

        List<Sample> samples = new ArrayList<>();
        try (RagEvalQdrantServer server = new RagEvalQdrantServer(JSON, chunks, RagOfflineEvalGateTest::denseVector)) {
            QdrantClient client = new QdrantClient(server.url(), RagEvalQdrantServer.COLLECTION, JSON);
            ChunkRetriever retriever = new ChunkRetriever(new OfflineEmbedding(), client, CANDIDATE_LIMIT, 0.7);
            int scopeProbes = 0;
            for (GoldenQuery query : corpus.queries()) {
                Map<Mode, List<Chunk>> rankings = retrieve(server, retriever, query, query.allowedMaterialIds());
                Set<UUID> relevant = query.relevantChunkIds().stream().map(RagOfflineEvalGateTest::pointId)
                        .collect(Collectors.toUnmodifiableSet());
                samples.add(new Sample(query, relevant, rankings));
                if (CROSS_SCOPE.equals(query.slice())) {
                    Set<UUID> competitors = query.outOfScopeChunkIds().stream().map(RagOfflineEvalGateTest::pointId)
                            .collect(Collectors.toUnmodifiableSet());
                    List<Long> expandedScope = Stream.concat(query.allowedMaterialIds().stream(),
                            competitors.stream().map(truth::get).map(Chunk::materialId)).distinct().toList();
                    List<Chunk> expanded = retrieve(server, retriever, query, expandedScope).get(Mode.RRF_LENGTH);
                    assertThat(expanded.stream().limit(TOP_K).map(Chunk::id).toList())
                            .as("%s finds an annotated competitor when its material is included", query.id())
                            .anyMatch(competitors::contains);
                    scopeProbes++;
                }
            }
            server.assertCoverage(samples.size() + scopeProbes);
        }

        System.out.println("RagOfflineEvalGateTest");
        System.out.printf(Locale.ROOT,
                "%-19s %-15s %7s %9s %7s %8s %8s %12s %7s%n",
                "Slice", "Mode", "Queries", "Recall@5", "Top-1", "MRR@5", "NDCG@5", "Faithfulness", "Leaks");
        Map<Mode, Metrics> overall = report("all", samples, truth);
        Map<String, Map<Mode, Metrics>> bySlice = SLICES.stream().collect(Collectors.toMap(
                Function.identity(), slice -> report(slice, samples.stream()
                        .filter(sample -> slice.equals(sample.query().slice())).toList(), truth)));

        Metrics normalized = overall.get(Mode.RRF_LENGTH);
        assertThat(normalized.recallAt5()).as("labeled Recall@5").isGreaterThanOrEqualTo(0.95);
        for (Mode single : List.of(Mode.DENSE, Mode.SPARSE)) {
            assertThat(normalized.topOne()).as("hybrid + length Top-1 vs %s", single)
                    .isGreaterThan(overall.get(single).topOne());
            assertThat(normalized.mrrAt5()).as("hybrid + length MRR@5 vs %s", single)
                    .isGreaterThan(overall.get(single).mrrAt5());
            assertThat(normalized.ndcgAt5()).as("hybrid + length NDCG@5 vs %s", single)
                    .isGreaterThanOrEqualTo(overall.get(single).ndcgAt5());
        }
        Map<Mode, Metrics> shortExam = bySlice.get(SHORT_EXAM);
        assertThat(shortExam.get(Mode.RRF_LENGTH).topOne()).as("short exam Top-1 with length vs RRF")
                .isGreaterThan(shortExam.get(Mode.RRF).topOne());
        assertCitationMetrics("all", overall);
        bySlice.forEach(RagOfflineEvalGateTest::assertCitationMetrics);
    }

    private static Map<Mode, List<Chunk>> retrieve(RagEvalQdrantServer server, ChunkRetriever retriever,
                                                   GoldenQuery query, List<Long> materials) {
        List<Chunk> normalized = retriever.retrieve(query.text(), materials);
        QueryTrace trace = server.takeTrace(query.id());
        Set<Long> scope = Set.copyOf(materials);
        assertThat(trace.dense().materialIds()).as("%s dense scope", query.id()).isEqualTo(scope);
        assertThat(trace.sparse().materialIds()).as("%s sparse scope", query.id()).isEqualTo(scope);
        assertThat(trace.dense().limit()).as("%s dense prefetch limit", query.id()).isEqualTo(CANDIDATE_LIMIT);
        assertThat(trace.sparse().limit()).as("%s sparse prefetch limit", query.id()).isEqualTo(CANDIDATE_LIMIT);
        assertThat(trace.limit()).as("%s fusion limit", query.id()).isEqualTo(CANDIDATE_LIMIT);
        assertThat(trace.dense().vector()).as("%s dense query input", query.id())
                .containsExactly(denseVector(query.text()));
        assertThat(trace.sparse().vector()).as("%s sparse query input", query.id())
                .isEqualTo(SparseVectorEncoder.encode(query.text()));
        assertThat(normalized).as("%s production retrieval", query.id()).isNotEmpty();
        assertThat(normalized).as("%s reranks the HTTP response", query.id()).extracting(Chunk::id)
                .containsExactlyInAnyOrderElementsOf(trace.rrf().stream().map(Chunk::id).toList());

        // Read the three raw rankings from that same request so all ablations share candidates and scope.
        return Map.of(Mode.DENSE, trace.dense().ranking(), Mode.SPARSE, trace.sparse().ranking(),
                Mode.RRF, trace.rrf(), Mode.RRF_LENGTH, normalized);
    }

    private static Map<Mode, Metrics> report(String slice, List<Sample> samples, Map<UUID, Chunk> truth) {
        Map<Mode, Metrics> table = new EnumMap<>(Mode.class);
        for (Mode mode : Mode.values()) {
            Metrics metrics = measure(samples, mode, truth);
            table.put(mode, metrics);
            System.out.printf(Locale.ROOT, "%-19s %-15s %7d %9.4f %7.4f %8.4f %8.4f %12.4f %7d%n",
                    slice, mode.label, samples.size(), metrics.recallAt5(), metrics.topOne(), metrics.mrrAt5(),
                    metrics.ndcgAt5(), metrics.faithfulness(), metrics.leaks());
        }
        return table;
    }

    private static Metrics measure(List<Sample> samples, Mode mode, Map<UUID, Chunk> truth) {
        double recall = 0;
        double topOne = 0;
        double mrr = 0;
        double ndcg = 0;
        long citations = 0;
        long faithful = 0;
        long leaks = 0;
        for (Sample sample : samples) {
            List<Chunk> results = sample.rankings().get(mode);
            Set<UUID> relevant = sample.relevant();
            int found = 0;
            double dcg = 0;
            double idealDcg = 0;
            for (int rank = 0; rank < Math.min(TOP_K, relevant.size()); rank++) {
                idealDcg += discount(rank);
            }
            for (int rank = 0; rank < results.size(); rank++) {
                Chunk returned = results.get(rank);
                Chunk expected = truth.get(returned.id());
                boolean allowed = sample.query().allowedMaterialIds().contains(returned.materialId());
                boolean faithfulCitation = allowed && expected != null && returned.materialId() == expected.materialId()
                        && expected.locator().equals(returned.locator());
                citations++;
                if (!allowed) {
                    leaks++;
                }
                if (faithfulCitation) {
                    faithful++;
                }
                if (rank < TOP_K && faithfulCitation && relevant.contains(returned.id())) {
                    if (found == 0) {
                        mrr += 1.0 / (rank + 1);
                    }
                    found++;
                    topOne += rank == 0 ? 1 : 0;
                    dcg += discount(rank);
                }
            }
            recall += found / (double) relevant.size();
            ndcg += dcg / idealDcg;
        }
        double total = samples.size();
        return new Metrics(recall / total, topOne / total, mrr / total, ndcg / total,
                citations == 0 ? 0 : faithful / (double) citations, leaks);
    }

    private static double discount(int zeroBasedRank) {
        return Math.log(2) / Math.log(zeroBasedRank + 2);
    }

    private static void assertCitationMetrics(String slice, Map<Mode, Metrics> modes) {
        modes.forEach((mode, metrics) -> {
            assertThat(metrics.leaks()).as("%s / %s scope leaks", slice, mode).isZero();
            assertThat(metrics.faithfulness()).as("%s / %s locator faithfulness", slice, mode).isEqualTo(1);
        });
    }

    private static Corpus loadCorpus() throws IOException {
        try (InputStream source = RagOfflineEvalGateTest.class.getResourceAsStream("/eval/rag-hybrid-eval.json")) {
            assertThat(source).as("external gold corpus").isNotNull();
            return JSON.readValue(source, Corpus.class);
        }
    }

    private static void validateCorpus(Corpus corpus, List<Chunk> chunks) {
        assertThat(chunks).hasSizeGreaterThanOrEqualTo(65);
        assertThat(corpus.chunks()).extracting(FixtureChunk::id).doesNotHaveDuplicates().doesNotContainNull();
        assertThat(chunks).extracting(Chunk::materialId, Chunk::locator).doesNotHaveDuplicates();
        assertThat(chunks).extracting(Chunk::text).doesNotHaveDuplicates().allSatisfy(text ->
                assertThat(text).isNotBlank().doesNotContain("…", "..."));

        List<GoldenQuery> queries = corpus.queries();
        assertThat(queries).hasSizeGreaterThanOrEqualTo(36);
        assertThat(queries).extracting(GoldenQuery::id).doesNotHaveDuplicates().doesNotContainNull();
        assertThat(queries).extracting(GoldenQuery::text).doesNotHaveDuplicates();
        assertThat(queries).extracting(GoldenQuery::slice).containsOnlyElementsOf(SLICES);
        for (String slice : SLICES) {
            long count = queries.stream().filter(query -> slice.equals(query.slice())).count();
            assertThat(count).as("%s query count", slice).isGreaterThanOrEqualTo(CROSS_SCOPE.equals(slice) ? 4 : 8);
        }

        Set<Long> materials = chunks.stream().map(Chunk::materialId).collect(Collectors.toSet());
        Map<String, FixtureChunk> byId = corpus.chunks().stream()
                .collect(Collectors.toMap(FixtureChunk::id, Function.identity()));
        for (GoldenQuery query : queries) {
            assertThat(query.text()).as("%s query text", query.id()).isNotBlank();
            assertThat(query.allowedMaterialIds()).as("%s material scope", query.id())
                    .isNotEmpty().doesNotHaveDuplicates();
            assertThat(materials).containsAll(query.allowedMaterialIds());
            assertThat(query.relevantChunkIds()).as("%s annotated evidence", query.id())
                    .isNotEmpty().doesNotHaveDuplicates();
            for (String relevantId : query.relevantChunkIds()) {
                FixtureChunk relevant = byId.get(relevantId);
                assertThat(relevant).as("%s evidence %s exists", query.id(), relevantId).isNotNull();
                assertThat(query.allowedMaterialIds()).contains(relevant.materialId());
                String question = query.text().strip().replaceFirst("[？?。！!]+$", "");
                assertThat(relevant.text().stripLeading()).as("%s evidence %s", query.id(), relevantId)
                        .doesNotStartWith(question);
            }
            if (CROSS_SCOPE.equals(query.slice())) {
                assertThat(query.outOfScopeChunkIds()).as("%s outside competitors", query.id())
                        .isNotEmpty().doesNotHaveDuplicates();
                for (String outsideId : query.outOfScopeChunkIds()) {
                    FixtureChunk outside = byId.get(outsideId);
                    assertThat(outside).as("%s outside competitor %s exists", query.id(), outsideId).isNotNull();
                    assertThat(query.allowedMaterialIds()).doesNotContain(outside.materialId());
                }
            }
        }
    }

    private static UUID pointId(String fixtureId) {
        return UUID.nameUUIDFromBytes(fixtureId.getBytes(StandardCharsets.UTF_8));
    }

    private static float[] denseVector(String text) {
        // The same Chinese concept features apply to every document and question.
        // Weak Han bigram features retain local wording without encoding rare abbreviations or exact numbers.
        float[] vector = new float[VECTOR_SIZE];
        for (int i = 0; i < TOPIC_ALIASES.size(); i++) {
            int matches = 0;
            for (String alias : TOPIC_ALIASES.get(i)) {
                if (text.contains(alias)) {
                    matches++;
                }
            }
            if (matches > 0) {
                vector[i] = (float) (1 + 0.35 * Math.log(matches));
            }
        }
        int previousHan = -1;
        for (int codePoint : text.codePoints().toArray()) {
            if (Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HAN) {
                previousHan = -1;
                continue;
            }
            if (previousHan >= 0) {
                int feature = TOPIC_ALIASES.size() + Math.floorMod(31 * previousHan + codePoint,
                        VECTOR_SIZE - TOPIC_ALIASES.size());
                vector[feature] = SURFACE_WEIGHT;
            }
            previousHan = codePoint;
        }
        return vector;
    }

    private static final class OfflineEmbedding extends EmbeddingClient {
        private OfflineEmbedding() {
            super("", "", "", 1, JSON);
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            return texts.stream().map(RagOfflineEvalGateTest::denseVector).toList();
        }
    }

    private enum Mode {
        DENSE("dense"), SPARSE("sparse"), RRF("RRF"), RRF_LENGTH("RRF + length");

        private final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    private record Corpus(List<FixtureChunk> chunks, List<GoldenQuery> queries) {
    }

    private record FixtureChunk(String id, long materialId, String locator, String text) {
        Chunk toChunk() {
            assertThat(id).isNotBlank();
            assertThat(materialId).isPositive();
            assertThat(locator).matches("[pst]:[0-9]+:[0-9]+");
            String[] coordinates = locator.split(":");
            long begin = Long.parseLong(coordinates[1]);
            long end = Long.parseLong(coordinates[2]);
            Locator position = switch (coordinates[0]) {
                case "p" -> new Locator(Math.toIntExact(begin), null, Math.toIntExact(end), null, null);
                case "s" -> new Locator(null, Math.toIntExact(begin), Math.toIntExact(end), null, null);
                case "t" -> {
                    assertThat(end).as("%s video end", id).isGreaterThan(begin);
                    yield new Locator(null, null, null, begin, end);
                }
                default -> throw new IllegalArgumentException("Invalid locator " + locator);
            };
            UUID uuid = pointId(id);
            ChunkType type = position.startMs() == null ? ChunkType.BLOCK : ChunkType.SEGMENT;
            return new Chunk(uuid, materialId, type, uuid.getLeastSignificantBits() & Long.MAX_VALUE, text, position);
        }
    }

    private record GoldenQuery(String id, String slice, String text, List<Long> allowedMaterialIds,
                               List<String> relevantChunkIds, List<String> outOfScopeChunkIds) {
    }

    private record Sample(GoldenQuery query, Set<UUID> relevant, Map<Mode, List<Chunk>> rankings) {
    }

    private record Metrics(double recallAt5, double topOne, double mrrAt5, double ndcgAt5,
                           double faithfulness, long leaks) {
    }
}
