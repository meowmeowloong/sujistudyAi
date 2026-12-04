package com.sujistudy.rag;

import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.QdrantClient.SearchHit;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChunkRetrieverTest {

    private static final List<Long> MATERIAL_IDS = List.of(15L);
    private static final float[] VECTOR = {0.25f};

    private final EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
    private final QdrantClient qdrantClient = mock(QdrantClient.class);
    private final ChunkRetriever retriever = new ChunkRetriever(embeddingClient, qdrantClient, 20, 0.7);

    @Test
    void combinesCosineAndBigramOverlap() {
        String question = "网络协议";
        Chunk lexical = chunk(1L, 15L, "常见网络协议");
        Chunk partial = chunk(2L, 15L, "网络框架");
        Chunk semantic = chunk(3L, 15L, "不同计算机之间怎样交流");
        givenHits(question, List.of(new SearchHit(semantic, 0.8), new SearchHit(partial, 0.7),
                new SearchHit(lexical, 0.5)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(lexical, partial, semantic);
        assertThat(new ChunkRetriever(embeddingClient, qdrantClient, 20, 1.0).retrieve(question, MATERIAL_IDS))
                .containsExactly(semantic, partial, lexical);
    }

    @Test
    void usesQdrantScoresAsCosineValues() {
        String question = "网络协议";
        Chunk semantic = chunk(1L, 15L, "不同计算机之间怎样交流");
        Chunk lexical = chunk(2L, 15L, "网络协议");
        givenHits(question, List.of(new SearchHit(semantic, 0.9), new SearchHit(lexical, 0.4)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(semantic, lexical);
    }

    @Test
    void filtersOutOfRangeHitsAndTruncatesAfterCodePointScoring() {
        String question = "😀甲";
        Chunk unauthorized = chunk(1L, 99L, question);
        Chunk semantic = chunk(2L, 15L, "表情符号");
        Chunk longText = chunk(3L, 15L, "😀".repeat(505));
        givenHits(question, List.of(new SearchHit(unauthorized, 1.0), new SearchHit(semantic, 0.6),
                new SearchHit(longText, 0.5)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).containsExactly(semantic,
                new Chunk(longText.id(), longText.materialId(), longText.chunkType(), longText.sourceId(),
                        "😀".repeat(500), longText.locator()));
    }

    @Test
    void keepsLexicalEvidenceBeyondTheReturnedTextLimitInTheScore() {
        String question = "网络协议";
        Chunk lexical = chunk(1L, 15L, "甲".repeat(500) + question);
        Chunk semantic = chunk(2L, 15L, "不同计算机之间怎样交流");
        givenHits(question, List.of(new SearchHit(semantic, 0.8), new SearchHit(lexical, 0.5)));

        assertThat(retriever.retrieve(question, MATERIAL_IDS)).extracting(Chunk::id)
                .containsExactly(lexical.id(), semantic.id());
    }

    @Test
    void skipsEmbeddingAndSearchWhenNoMaterialsAreAllowed() {
        assertThat(retriever.retrieve("网络协议", List.of())).isEmpty();
        verifyNoInteractions(embeddingClient, qdrantClient);
    }

    @Test
    void returnsEmptyWhenQdrantIsUnavailable() {
        String question = "网络协议";
        when(embeddingClient.embed(List.of(question))).thenReturn(List.of(VECTOR));
        when(qdrantClient.search(VECTOR, MATERIAL_IDS, 20))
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

    private void givenHits(String question, List<SearchHit> hits) {
        when(embeddingClient.embed(List.of(question))).thenReturn(List.of(VECTOR));
        when(qdrantClient.search(VECTOR, MATERIAL_IDS, 20)).thenReturn(hits);
    }

    private static Chunk chunk(long id, long materialId, String text) {
        return new Chunk(new UUID(0L, id), materialId, ChunkType.SEGMENT, id, text,
                new Locator(null, null, null, 1_000L, 2_000L));
    }
}
