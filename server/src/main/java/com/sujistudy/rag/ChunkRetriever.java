package com.sujistudy.rag;

import com.sujistudy.rag.QdrantClient.SearchHit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
public class ChunkRetriever {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkRetriever.class);
    private static final int MAX_TEXT_LENGTH = 500;
    private static final double DEFAULT_VECTOR_WEIGHT = 0.7;

    private final EmbeddingClient embeddingClient;
    private final QdrantClient qdrantClient;
    private final int topK;
    private final double vectorWeight;

    public ChunkRetriever(EmbeddingClient embeddingClient,
                          QdrantClient qdrantClient,
                          @Value("${SUJISTUDY_RAG_TOP_K:20}") int topK,
                          @Value("${SUJISTUDY_RAG_VECTOR_WEIGHT:" + DEFAULT_VECTOR_WEIGHT + "}") double vectorWeight) {
        this.embeddingClient = embeddingClient;
        this.qdrantClient = qdrantClient;
        this.topK = topK;
        this.vectorWeight = vectorWeight >= 0.0 && vectorWeight <= 1.0 ? vectorWeight : DEFAULT_VECTOR_WEIGHT;
    }

    public List<Chunk> retrieve(String question, List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty() || question == null || question.isBlank() || topK <= 0) {
            return List.of();
        }
        try {
            List<Long> scope = List.copyOf(materialIds);
            Set<Long> allowed = Set.copyOf(scope);
            float[] vector = embeddingClient.embed(List.of(question)).get(0);
            Set<String> questionBigrams = bigrams(question);
            return qdrantClient.search(vector, scope, topK).stream()
                    .filter(hit -> allowed.contains(hit.chunk().materialId()))
                    .map(hit -> new RankedChunk(hit.chunk(), mixedScore(hit, questionBigrams)))
                    .sorted(Comparator.comparingDouble(RankedChunk::score).reversed())
                    .limit(topK)
                    .map(ranked -> truncate(ranked.chunk()))
                    .toList();
        } catch (RuntimeException exception) {
            LOGGER.warn("问答向量检索失败，使用二元组检索，异常类型 {}", exception.getClass().getSimpleName());
            return List.of();
        }
    }

    private double mixedScore(SearchHit hit, Set<String> questionBigrams) {
        // Cosine 集合的 score 已是余弦相似度，钳制只处理浮点误差。
        double cosine = Math.max(-1.0, Math.min(1.0, hit.score()));
        double overlap = 0.0;
        if (!questionBigrams.isEmpty()) {
            long shared = bigrams(hit.chunk().text()).stream().filter(questionBigrams::contains).count();
            overlap = (double) shared / questionBigrams.size();
        }
        return vectorWeight * cosine + (1.0 - vectorWeight) * overlap;
    }

    private static Set<String> bigrams(String text) {
        int[] characters = text.toLowerCase(Locale.ROOT).codePoints().toArray();
        Set<String> pairs = new HashSet<>();
        for (int i = 0; i + 1 < characters.length; i++) {
            pairs.add(new String(characters, i, 2));
        }
        return pairs;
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
