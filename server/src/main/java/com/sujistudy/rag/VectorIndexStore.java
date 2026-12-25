package com.sujistudy.rag;

import java.util.List;

public interface VectorIndexStore extends AutoCloseable {

    void ensureCollection();

    void deleteByMaterial(long materialId);

    void upsert(List<Chunk> chunks, List<float[]> vectors);

    default void upsert(List<Chunk> chunks, List<float[]> vectors, List<SparseVector> sparseVectors) {
        if (sparseVectors != null && sparseVectors.size() != chunks.size()) {
            throw new RagUnavailableException("向量索引写入的片段数量和稀疏向量数量不一致");
        }
        upsert(chunks, vectors);
    }

    List<QdrantClient.SearchHit> search(float[] vector, List<Long> materialIds, int limit);

    List<QdrantClient.SearchHit> queryHybrid(float[] denseVector, SparseVector sparseVector,
                                             List<Long> materialIds, int prefetchLimit, int limit);

    @Override
    default void close() {
    }
}
