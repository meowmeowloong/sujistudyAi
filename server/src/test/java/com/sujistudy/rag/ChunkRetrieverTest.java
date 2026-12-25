package com.sujistudy.rag;

import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.QdrantClient.SearchHit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChunkRetrieverTest {

    private static final List<Long> MATERIAL_IDS = List.of(15L);
    private static final float[] VECTOR = {0.25f};

    private final EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
    private final QdrantClient qdrantClient = mock(QdrantClient.class);
    private final ChunkRetriever retriever = new ChunkRetriever(embeddingClient, qdrantClient, 20, 0.7);

    @Test
    void normalizesRrfScoresByLogarithmicLengthToPreferConciseAnswers() {
        String question = "网络协议";
        Chunk concise = chunk(1L, 15L, "网络协议");
        Chunk verbose = chunk(2L, 15L, "网络协议".repeat(100));
        givenHits(question, List.of(new SearchHit(verbose, 0.8), new SearchHit(concise, 0.7)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(concise, verbose);
        assertThat(ChunkRetriever.lengthNormalizedScore(0.8, verbose.text()))
                .isLessThan(ChunkRetriever.lengthNormalizedScore(0.7, concise.text()));
    }

    @Test
    void preservesQdrantRrfOrderForEqualLengthChunks() {
        String question = "网络协议";
        Chunk first = chunk(1L, 15L, "常见网络协议");
        Chunk second = chunk(2L, 15L, "不同网络协议");
        Chunk third = chunk(3L, 15L, "网络协议分层");
        givenHits(question, List.of(new SearchHit(first, 0.9), new SearchHit(second, 0.5),
                new SearchHit(third, 0.2)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(first, second, third);
    }

    @Test
    void filtersOutOfRangeHitsAndTruncatesAfterScoringByCodePoint() {
        String question = "😀甲";
        Chunk unauthorized = chunk(1L, 99L, question);
        Chunk semantic = chunk(2L, 15L, "表情符号");
        String longText = "😀".repeat(505);
        Chunk longChunk = chunk(3L, 15L, longText);
        givenHits(question, List.of(new SearchHit(unauthorized, 1.0), new SearchHit(semantic, 0.6),
                new SearchHit(longChunk, 0.5)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(semantic,
                new Chunk(longChunk.id(), longChunk.materialId(), longChunk.chunkType(), longChunk.sourceId(),
                        "😀".repeat(500), longChunk.locator()));
    }

    @Test
    void limitsReturnedChunksToTopK() {
        String question = "传输控制";
        List<SearchHit> hits = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> new SearchHit(chunk(i + 1L, 15L, "传输控制" + i), 1.0 - i * 0.1))
                .toList();
        givenHits(question, hits);
        var limited = new ChunkRetriever(embeddingClient, qdrantClient, 2, 0.7);

        assertThat(limited.retrieve(question, MATERIAL_IDS)).extracting(Chunk::id)
                .containsExactly(hits.get(0).chunk().id(), hits.get(1).chunk().id());
    }

    @Test
    void passesEncodedQuestionSparseVectorAndTopKToHybridQuery() {
        String question = "TCP 三次握手";
        Chunk hit = chunk(1L, 15L, "三次握手");
        givenHits(question, List.of(new SearchHit(hit, 0.8)));
        var sparseCaptor = ArgumentCaptor.forClass(SparseVector.class);

        retriever.retrieve(question, MATERIAL_IDS);

        verify(qdrantClient).queryHybrid(eq(VECTOR), sparseCaptor.capture(), eq(MATERIAL_IDS), eq(20), eq(20));
        assertThat(sparseCaptor.getValue()).isEqualTo(SparseVectorEncoder.encode(question));
    }

    @Test
    void skipsEmbeddingAndSearchWhenNoMaterialsAreAllowed() {
        assertThat(retriever.retrieve("网络协议", List.of())).isEmpty();
        assertThat(retriever.retrieve(" ", MATERIAL_IDS)).isEmpty();
        verifyNoInteractions(embeddingClient, qdrantClient);
    }

    @Test
    void returnsEmptyWhenQdrantIsUnavailable() {
        String question = "网络协议";
        when(embeddingClient.embed(List.of(question))).thenReturn(List.of(VECTOR));
        when(qdrantClient.queryHybrid(eq(VECTOR), any(SparseVector.class), eq(MATERIAL_IDS), anyInt(), anyInt()))
                .thenThrow(new RagUnavailableException("Qdrant 不可用"));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).isEmpty();
    }

    @Test
    void returnsEmptyWhenEmbeddingIsUnavailable() {
        String question = "网络协议";
        when(embeddingClient.embed(List.of(question))).thenThrow(new RagUnavailableException("向量网关不可用"));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).isEmpty();
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void fallsBackToDatabaseBigramSearchWhenEmbeddingIsUnavailable() {
        var blockMapper = mock(com.sujistudy.mapper.MaterialBlockMapper.class);
        var segmentMapper = mock(com.sujistudy.mapper.VideoSegmentMapper.class);
        var block = new com.sujistudy.entity.MaterialBlock();
        block.setId(41L);
        block.setMaterialId(15L);
        block.setBlockType("PARAGRAPH");
        block.setPageNo(3);
        block.setBlockIndex(1);
        block.setText("数据链路层负责成帧、差错控制与流量控制。");
        var unrelated = new com.sujistudy.entity.MaterialBlock();
        unrelated.setId(42L);
        unrelated.setMaterialId(15L);
        unrelated.setBlockType("PARAGRAPH");
        unrelated.setPageNo(4);
        unrelated.setBlockIndex(2);
        unrelated.setText("应用层提供 HTTP 与 DNS 服务。");
        when(blockMapper.selectList(any())).thenReturn(List.of(unrelated, block));
        when(segmentMapper.selectList(any())).thenReturn(List.of());
        when(embeddingClient.embed(List.of("数据链路层"))).thenThrow(new RagUnavailableException("429"));
        retriever.setFallbackMappers(blockMapper, segmentMapper);

        var hits = retriever.retrieve("数据链路层", MATERIAL_IDS);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).sourceId()).isEqualTo(41L);
        assertThat(hits.get(0).chunkType()).isEqualTo(ChunkType.BLOCK);
        assertThat(hits.get(0).text()).contains("数据链路层");
    }

    private void givenHits(String question, List<SearchHit> hits) {
        when(embeddingClient.embed(List.of(question))).thenReturn(List.of(VECTOR));
        when(qdrantClient.queryHybrid(eq(VECTOR), any(SparseVector.class), eq(MATERIAL_IDS), anyInt(), anyInt()))
                .thenReturn(hits);
    }

    private static Chunk chunk(long id, long materialId, String text) {
        return new Chunk(new UUID(0L, id), materialId, ChunkType.SEGMENT, id, text,
                new Locator(null, null, null, 1_000L, 2_000L));
    }
}
