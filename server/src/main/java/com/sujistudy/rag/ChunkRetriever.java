package com.sujistudy.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Service
public class ChunkRetriever {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkRetriever.class);
    private static final int MAX_TEXT_LENGTH = 500;
    private static final double LENGTH_NORMALIZATION = 0.1;

    private final EmbeddingClient embeddingClient;
    private final QdrantClient qdrantClient;
    private final int topK;

    public ChunkRetriever(EmbeddingClient embeddingClient,
                          QdrantClient qdrantClient,
                          @Value("${SUJISTUDY_RAG_TOP_K:20}") int topK,
                          @Value("${SUJISTUDY_RAG_VECTOR_WEIGHT:0.7}") double vectorWeight) {
        this.embeddingClient = embeddingClient;
        this.qdrantClient = qdrantClient;
        this.topK = topK;
    }

    public List<Chunk> retrieve(String question, List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty() || question == null || question.isBlank() || topK <= 0) {
            return List.of();
        }
        try {
            List<Long> scope = List.copyOf(materialIds);
            Set<Long> allowed = Set.copyOf(scope);
            float[] vector = embeddingClient.embed(List.of(question)).get(0);
            SparseVector sparseVector = SparseVectorEncoder.encode(question);
            return qdrantClient.queryHybrid(vector, sparseVector, scope, topK, topK).stream()
                    .filter(hit -> allowed.contains(hit.chunk().materialId()))
                    .map(hit -> new RankedChunk(hit.chunk(),
                            lengthNormalizedScore(hit.score(), hit.chunk().text())))
                    .sorted(Comparator.comparingDouble(RankedChunk::score).reversed())
                    .limit(topK)
                    .map(ranked -> truncate(ranked.chunk()))
                    .toList();
        } catch (RuntimeException exception) {
            LOGGER.warn("问答向量检索失败，使用二元组检索，异常类型 {}", exception.getClass().getSimpleName());
            return List.of();
        }
    }

    static double lengthNormalizedScore(double rrfScore, String text) {
        int length = text == null ? 1 : Math.max(1, text.codePointCount(0, text.length()));
        return rrfScore / (1.0 + LENGTH_NORMALIZATION * Math.log1p(length));
    }

    private static Chunk truncate(Chunk chunk) {
        String text = chunk.text();
        if (text.codePointCount(0, text.length()) <= MAX_TEXT_LENGTH) {
            return chunk;
        }
        String truncated = text.substring(0, text.offsetByCodePoints(0, MAX_TEXT_LENGTH));
        return new Chunk(chunk.id(), chunk.materialId(), chunk.chunkType(), chunk.sourceId(), truncated, chunk.locator());
    }

    private record RankedChunk(Chunk chunk, double score) {
    }
}
