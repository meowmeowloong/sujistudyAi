package com.sujistudy.rag;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.MaterialOcrText;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class MaterialIndexService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MaterialIndexService.class);

    private final MaterialMapper materials;
    private final MaterialBlockMapper blocks;
    private final VideoSegmentMapper segments;
    private final ChunkingService chunking;
    private final EmbeddingClient embedding;
    private final VectorIndexStore vectorIndexStore;
    private final ConcurrentHashMap<Long, LockSlot> locks = new ConcurrentHashMap<>();

    public MaterialIndexService(MaterialMapper materials, MaterialBlockMapper blocks, VideoSegmentMapper segments,
                                ChunkingService chunking, EmbeddingClient embedding,
                                VectorIndexStore vectorIndexStore) {
        this.materials = materials;
        this.blocks = blocks;
        this.segments = segments;
        this.chunking = chunking;
        this.embedding = embedding;
        this.vectorIndexStore = vectorIndexStore;
    }

    // 预处理与管理员回填共用此服务，同一材料串行重建以防删除与写入交错。
    public int indexMaterial(long materialId) {
        LockSlot slot = acquireLock(materialId);
        try {
            return indexMaterialLocked(materialId);
        } finally {
            releaseLock(materialId, slot);
        }
    }

    int trackedLockCount() {
        return locks.size();
    }

    private int indexMaterialLocked(long materialId) {
        Long previousUserId = UserContext.current();
        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
        try {
            Material material = materials.selectById(materialId);
            if (material != null && previousUserId == null && material.getUserId() != null) {
                UserContext.set(material.getUserId());
            }
            MaterialType type = material == null ? null : material.getMaterialType();
            List<Chunk> chunks;
            if (type == MaterialType.VIDEO) {
                chunks = chunking.chunkSegments(segments.selectList(Wrappers.<VideoSegment>lambdaQuery()
                        .eq(VideoSegment::getMaterialId, materialId)
                        .orderByAsc(VideoSegment::getStartMs)));
            } else if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE
                    || type == MaterialType.PAST_EXAM || type == MaterialType.QUIZ
                    || type == MaterialType.ASSIGNMENT) {
                List<MaterialBlock> allBlocks = blocks.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                        .eq(MaterialBlock::getMaterialId, materialId)
                        .orderByAsc(MaterialBlock::getBlockIndex));
                List<MaterialBlock> indexable = new ArrayList<>();
                for (MaterialBlock block : allBlocks) {
                    if (!"IMAGE".equals(block.getBlockType())) {
                        indexable.add(block);
                        continue;
                    }
                    MaterialBlock ocrBlock = MaterialOcrText.toIndexBlock(block);
                    if (ocrBlock != null) {
                        indexable.add(ocrBlock);
                    }
                }
                chunks = chunking.chunkBlocks(indexable);
            } else {
                return 0;
            }

            vectorIndexStore.ensureCollection();
            vectorIndexStore.deleteByMaterial(materialId);
            if (chunks.isEmpty()) {
                return 0;
            }
            List<float[]> vectors = embedding.embed(chunks.stream().map(Chunk::text).toList());
            writeChunks(materialId, chunks, vectors);
            return chunks.size();
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 向量索引失败，待重建", materialId, exception);
            return 0;
        } finally {
            UserContext.set(previousUserId, previousOwnKeyRequired);
        }
    }

    private void writeChunks(long materialId, List<Chunk> chunks, List<float[]> vectors) {
        try {
            vectorIndexStore.upsert(chunks, vectors);
        } catch (RuntimeException writeFailure) {
            // 批次写入可能已部分成功，尽力清理本次写入留下的点。
            try {
                vectorIndexStore.deleteByMaterial(materialId);
            } catch (RuntimeException cleanupFailure) {
                if (cleanupFailure != writeFailure) {
                    writeFailure.addSuppressed(cleanupFailure);
                }
            }
            throw writeFailure;
        }
    }

    private LockSlot acquireLock(long materialId) {
        LockSlot slot = locks.compute(materialId, (id, existing) -> {
            LockSlot target = existing == null ? new LockSlot() : existing;
            target.references++;
            return target;
        });
        slot.lock.lock();
        return slot;
    }

    private void releaseLock(long materialId, LockSlot slot) {
        try {
            slot.lock.unlock();
        } finally {
            locks.computeIfPresent(materialId, (id, existing) -> {
                if (existing != slot) {
                    return existing;
                }
                existing.references--;
                return existing.references <= 0 && !existing.lock.isLocked() ? null : existing;
            });
        }
    }

    private static final class LockSlot {
        private final ReentrantLock lock = new ReentrantLock();
        private int references;
    }
}
