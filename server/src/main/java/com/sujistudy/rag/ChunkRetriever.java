package com.sujistudy.rag;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.MaterialOcrText;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
public class ChunkRetriever {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkRetriever.class);
    private static final int MAX_TEXT_LENGTH = 500;
    private static final double LENGTH_NORMALIZATION = 0.1;
    private static final int MAX_FALLBACK_SCAN_PER_TABLE = 5_000;

    private final EmbeddingClient embeddingClient;
    private final VectorIndexStore vectorIndexStore;
    private final int topK;
    private MaterialBlockMapper materialBlockMapper;
    private VideoSegmentMapper videoSegmentMapper;

    public ChunkRetriever(EmbeddingClient embeddingClient,
                          VectorIndexStore vectorIndexStore,
                          @Value("${SUJISTUDY_RAG_TOP_K:20}") int topK,
                          @Value("${SUJISTUDY_RAG_VECTOR_WEIGHT:0.7}") double vectorWeight) {
        this.embeddingClient = embeddingClient;
        this.vectorIndexStore = vectorIndexStore;
        this.topK = topK;
    }

    @Autowired(required = false)
    public void setFallbackMappers(MaterialBlockMapper materialBlockMapper, VideoSegmentMapper videoSegmentMapper) {
        this.materialBlockMapper = materialBlockMapper;
        this.videoSegmentMapper = videoSegmentMapper;
    }

    public List<Chunk> retrieve(String question, List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty() || question == null || question.isBlank() || topK <= 0) {
            return List.of();
        }
        List<Long> scope = List.copyOf(materialIds);
        Set<Long> allowed = Set.copyOf(scope);
        SparseVector sparseVector = SparseVectorEncoder.encode(question);
        try {
            float[] vector = embeddingClient.embed(List.of(question)).get(0);
            return rankAndTruncate(vectorIndexStore.queryHybrid(vector, sparseVector, scope, topK, topK), allowed);
        } catch (RuntimeException exception) {
            LOGGER.warn("问答向量检索失败，使用二元组检索，异常类型 {}", exception.getClass().getSimpleName());
            List<Chunk> fallback = retrieveWithSparseIndex(sparseVector, scope, allowed);
            if (!fallback.isEmpty()) {
                return fallback;
            }
            return retrieveWithBigramFallback(question, scope, allowed);
        }
    }

    private List<Chunk> retrieveWithSparseIndex(SparseVector sparseVector, List<Long> scope, Set<Long> allowed) {
        if (!(vectorIndexStore instanceof LuceneVectorIndexStore) || sparseVector == null || sparseVector.isEmpty()) {
            return List.of();
        }
        try {
            return rankAndTruncate(vectorIndexStore.queryHybrid(null, sparseVector, scope, topK, topK), allowed);
        } catch (RuntimeException exception) {
            LOGGER.debug("本地稀疏索引兜底失败，异常类型 {}", exception.getClass().getSimpleName());
            return List.of();
        }
    }

    private List<Chunk> retrieveWithBigramFallback(String question, List<Long> scope, Set<Long> allowed) {
        if (materialBlockMapper == null && videoSegmentMapper == null) {
            return List.of();
        }
        String normalizedQuery = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        Set<String> queryBigrams = bigrams(normalizedQuery);
        if (queryBigrams.isEmpty() && normalizedQuery.isEmpty()) {
            return List.of();
        }
        List<RankedChunk> candidates = new ArrayList<>();
        if (materialBlockMapper != null) {
            List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .in(MaterialBlock::getMaterialId, scope)
                    .in(MaterialBlock::getBlockType, "PARAGRAPH", "TITLE", "TABLE", "LIST", "IMAGE")
                    .orderByAsc(MaterialBlock::getMaterialId, MaterialBlock::getBlockIndex)
                    .last("LIMIT " + MAX_FALLBACK_SCAN_PER_TABLE));
            if (blocks != null) {
                for (MaterialBlock block : blocks) {
                    if (block == null || block.getMaterialId() == null || !allowed.contains(block.getMaterialId())) {
                        continue;
                    }
                    String blockText = "IMAGE".equals(block.getBlockType())
                            ? MaterialOcrText.formattedOcrText(block)
                            : block.getText();
                    if (blockText == null || blockText.isBlank()) {
                        continue;
                    }
                    double score = bigramScore(normalizedQuery, queryBigrams, blockText);
                    if (score <= 0) {
                        continue;
                    }
                    ChunkType chunkType = ChunkType.BLOCK;
                    Locator locator = new Locator(block.getPageNo(), block.getSlideNo(), block.getBlockIndex(), null, null);
                    candidates.add(new RankedChunk(new Chunk(fallbackId(chunkType, block.getId()), block.getMaterialId(),
                            chunkType, block.getId(), blockText, locator), score));
                }
            }
        }
        if (videoSegmentMapper != null) {
            List<VideoSegment> segments = videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                    .in(VideoSegment::getMaterialId, scope)
                    .orderByAsc(VideoSegment::getMaterialId, VideoSegment::getStartMs)
                    .last("LIMIT " + MAX_FALLBACK_SCAN_PER_TABLE));
            if (segments != null) {
                for (VideoSegment segment : segments) {
                    if (segment == null || segment.getMaterialId() == null || !allowed.contains(segment.getMaterialId())) {
                        continue;
                    }
                    double score = bigramScore(normalizedQuery, queryBigrams, segment.getText());
                    if (score <= 0) {
                        continue;
                    }
                    Locator locator = new Locator(null, null, null, segment.getStartMs(), segment.getEndMs());
                    candidates.add(new RankedChunk(new Chunk(fallbackId(ChunkType.SEGMENT, segment.getId()),
                            segment.getMaterialId(), ChunkType.SEGMENT, segment.getId(), segment.getText(), locator), score));
                }
            }
        }
        return candidates.stream()
                .sorted(Comparator.comparingDouble(RankedChunk::score).reversed())
                .limit(topK)
                .map(ranked -> truncate(ranked.chunk()))
                .toList();
    }

    private List<Chunk> rankAndTruncate(List<QdrantClient.SearchHit> hits, Set<Long> allowed) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        return hits.stream()
                .filter(hit -> hit != null && hit.chunk() != null && allowed.contains(hit.chunk().materialId()))
                .map(hit -> new RankedChunk(hit.chunk(),
                        lengthNormalizedScore(hit.score(), hit.chunk().text())))
                .sorted(Comparator.comparingDouble(RankedChunk::score).reversed())
                .limit(topK)
                .map(ranked -> truncate(ranked.chunk()))
                .toList();
    }

    static double bigramScore(String normalizedQuery, Set<String> queryBigrams, String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        String normalizedText = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (normalizedText.isEmpty()) {
            return 0;
        }
        int hits = 0;
        if (queryBigrams.isEmpty()) {
            hits = normalizedText.contains(normalizedQuery) ? 1 : 0;
        } else {
            Set<String> textBigrams = bigrams(normalizedText);
            for (String bigram : queryBigrams) {
                if (textBigrams.contains(bigram)) {
                    hits++;
                }
            }
            if (hits == 0 && normalizedQuery.length() >= 2 && normalizedText.contains(normalizedQuery)) {
                hits = 1;
            }
        }
        if (hits == 0) {
            return 0;
        }
        double bonus = normalizedQuery.length() >= 2 && normalizedText.contains(normalizedQuery) ? 2.0 : 0.0;
        return (hits + bonus) / Math.log1p(Math.max(1, normalizedText.length()));
    }

    private static Set<String> bigrams(String text) {
        if (text == null || text.length() < 2) {
            return Set.of();
        }
        int[] codePoints = text.codePoints().toArray();
        Set<String> pairs = new HashSet<>();
        for (int i = 0; i + 1 < codePoints.length; i++) {
            pairs.add(new String(codePoints, i, 2));
        }
        return pairs;
    }

    private static UUID fallbackId(ChunkType type, Long sourceId) {
        long safeId = sourceId == null ? 0L : sourceId;
        return UUID.nameUUIDFromBytes((type.name() + ":" + safeId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
