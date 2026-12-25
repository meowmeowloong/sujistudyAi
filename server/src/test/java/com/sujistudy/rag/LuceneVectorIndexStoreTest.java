package com.sujistudy.rag;

import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.QdrantClient.SearchHit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

class LuceneVectorIndexStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void persistsIndexedChunksAcrossReopen() {
        Path indexDir = tempDir.resolve("index");
        Chunk chunk = chunk(10L, 3L, "计算机网络协议与分层结构", new Locator(2, null, 5, null, null));

        try (LuceneVectorIndexStore store = new LuceneVectorIndexStore(indexDir)) {
            store.ensureCollection();
            store.upsert(List.of(chunk), List.of(new float[]{1f, 0f, 0f, 0f}));
            List<SearchHit> hits = store.search(new float[]{1f, 0f, 0f, 0f}, List.of(10L), 5);
            assertThat(hits).singleElement().satisfies(hit -> {
                assertThat(hit.chunk().id()).isEqualTo(chunk.id());
                assertThat(hit.chunk().text()).isEqualTo(chunk.text());
                assertThat(hit.chunk().locator()).isEqualTo(chunk.locator());
                assertThat(hit.chunk().materialId()).isEqualTo(10L);
                assertThat(hit.chunk().chunkType()).isEqualTo(ChunkType.BLOCK);
                assertThat(hit.chunk().sourceId()).isEqualTo(3L);
            });
        }

        try (LuceneVectorIndexStore reopened = new LuceneVectorIndexStore(indexDir)) {
            List<SearchHit> hits = reopened.queryHybrid(new float[]{1f, 0f, 0f, 0f},
                    SparseVectorEncoder.encode("网络协议"), List.of(10L), 10, 5);
            assertThat(hits).singleElement().satisfies(hit -> {
                assertThat(hit.chunk().id()).isEqualTo(chunk.id());
                assertThat(hit.chunk().locator()).isEqualTo(chunk.locator());
            });
        }
    }

    @Test
    void isolatesMaterialsByMaterialIdFilterForDenseAndHybridSearch() {
        Chunk allowed = chunk(1L, 1L, "TCP 三次握手建立连接", new Locator(null, null, null, 0L, 1000L));
        Chunk hidden = chunk(2L, 2L, "TCP 三次握手建立连接", new Locator(null, null, null, 0L, 1000L));
        float[] queryVector = {1f, 0f, 0f, 0f};

        try (LuceneVectorIndexStore store = new LuceneVectorIndexStore(tempDir.resolve("index"))) {
            store.upsert(List.of(allowed, hidden),
                    List.of(new float[]{0.2f, 0.2f, 0f, 0f}, new float[]{1f, 0f, 0f, 0f}));

            assertThat(store.search(queryVector, List.of(1L), 10))
                    .extracting(hit -> hit.chunk().id())
                    .containsExactly(allowed.id());
            SparseVector sparse = SparseVectorEncoder.encode("三次握手");
            assertThat(store.queryHybrid(queryVector, sparse, List.of(1L), 10, 10))
                    .extracting(hit -> hit.chunk().materialId())
                    .containsOnly(1L);
            assertThat(store.queryHybrid(queryVector, sparse, List.of(2L), 10, 10))
                    .extracting(hit -> hit.chunk().materialId())
                    .containsOnly(2L);
            assertThat(store.search(queryVector, List.of(), 10)).isEmpty();
            assertThat(store.queryHybrid(queryVector, sparse, List.of(), 10, 10)).isEmpty();
        }
    }

    @Test
    void fusesDenseAndBm25RankingsWithRrf() {
        Chunk semanticOnly = chunk(1L, 1L, "操作系统进程调度与内存管理",
                new Locator(null, null, null, 0L, 1000L));
        Chunk keywordOnly = chunk(1L, 2L, "三次握手", new Locator(null, null, null, 1000L, 2000L));
        float[] queryVector = {1f, 0f, 0f, 0f};

        try (LuceneVectorIndexStore store = new LuceneVectorIndexStore(tempDir.resolve("index"))) {
            store.upsert(List.of(semanticOnly, keywordOnly),
                    List.of(new float[]{1f, 0f, 0f, 0f}, new float[]{0f, 1f, 0f, 0f}));

            List<SearchHit> denseOnly = store.search(queryVector, List.of(1L), 10);
            assertThat(denseOnly).hasSize(2);
            assertThat(denseOnly.get(0).chunk().id()).isEqualTo(semanticOnly.id());

            List<SearchHit> hybrid = store.queryHybrid(queryVector, SparseVectorEncoder.encode("三次握手"),
                    List.of(1L), 10, 10);
            assertThat(hybrid).hasSize(2);
            assertThat(hybrid.get(0).chunk().id()).isEqualTo(keywordOnly.id());
            assertThat(hybrid.get(1).chunk().id()).isEqualTo(semanticOnly.id());
            assertThat(hybrid.get(0).score())
                    .isCloseTo(1.0 / 60.0 + 1.0 / 61.0, offset(1e-9));
            assertThat(hybrid.get(1).score()).isCloseTo(1.0 / 60.0, offset(1e-9));
        }
    }

    @Test
    void handlesEmptyIndexAndRebuildsSafelyWhenVectorDimensionChanges() {
        Path indexDir = tempDir.resolve("index");
        Chunk twoDimensional = chunk(1L, 1L, "网络协议", new Locator(1, null, 0, null, null));
        Chunk threeDimensional = chunk(1L, 2L, "三次握手", new Locator(1, null, 1, null, null));

        try (LuceneVectorIndexStore store = new LuceneVectorIndexStore(indexDir)) {
            assertThat(store.search(new float[]{1f, 0f}, List.of(1L), 5)).isEmpty();
            assertThat(store.queryHybrid(new float[]{1f, 0f}, SparseVectorEncoder.encode("网络"),
                    List.of(1L), 5, 5)).isEmpty();
            store.deleteByMaterial(99L);

            store.upsert(List.of(twoDimensional), List.of(new float[]{1f, 0f}));
            assertThat(store.search(new float[]{1f, 0f}, List.of(1L), 5)).hasSize(1);
            assertThat(store.search(new float[]{1f, 0f, 0f}, List.of(1L), 5)).isEmpty();

            store.upsert(List.of(threeDimensional), List.of(new float[]{0f, 0f, 1f}));
            assertThat(store.search(new float[]{1f, 0f}, List.of(1L), 5)).isEmpty();
            assertThat(store.search(new float[]{0f, 0f, 1f}, List.of(1L), 5))
                    .singleElement()
                    .satisfies(hit -> assertThat(hit.chunk().id()).isEqualTo(threeDimensional.id()));
        }

        try (LuceneVectorIndexStore reopened = new LuceneVectorIndexStore(indexDir)) {
            assertThat(reopened.search(new float[]{0f, 0f, 1f}, List.of(1L), 5))
                    .singleElement()
                    .satisfies(hit -> assertThat(hit.chunk().id()).isEqualTo(threeDimensional.id()));
            assertThat(reopened.search(new float[]{1f, 0f}, List.of(1L), 5)).isEmpty();
        }
    }

    private static Chunk chunk(long materialId, long sourceId, String text, Locator locator) {
        UUID id = UUID.nameUUIDFromBytes((materialId + ":" + sourceId + ":" + text)
                .getBytes(StandardCharsets.UTF_8));
        return new Chunk(id, materialId, ChunkType.BLOCK, sourceId, text, locator);
    }
}
