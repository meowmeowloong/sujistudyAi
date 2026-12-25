package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.entity.VideoSummary;
import com.sujistudy.extract.PageRangeParser;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.rag.VectorIndexStore;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Service
public class MaterialService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MaterialService.class);

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final UploadSessionMapper uploadSessionMapper;
    private final VideoSummaryMapper videoSummaryMapper;
    private final StorageProvider storageProvider;
    private final VectorIndexStore vectorIndexStore;
    @Nullable
    private final ExecutorService cleanupExecutor;
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();

    public MaterialService(MaterialMapper materialMapper) {
        this(materialMapper, null, null, null, null, null, null, null, null, null);
    }

    @Autowired
    public MaterialService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                           QuestionMapper questionMapper, VideoSegmentMapper videoSegmentMapper,
                           VideoFrameMapper videoFrameMapper, UploadSessionMapper uploadSessionMapper,
                           VideoSummaryMapper videoSummaryMapper, @Nullable StorageProvider storageProvider,
                           @Nullable VectorIndexStore vectorIndexStore) {
        this(materialMapper, materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper,
                uploadSessionMapper, videoSummaryMapper, storageProvider, vectorIndexStore, createCleanupExecutor());
    }

    MaterialService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                    QuestionMapper questionMapper, VideoSegmentMapper videoSegmentMapper,
                    VideoFrameMapper videoFrameMapper, UploadSessionMapper uploadSessionMapper,
                    VideoSummaryMapper videoSummaryMapper, @Nullable StorageProvider storageProvider,
                    @Nullable VectorIndexStore vectorIndexStore, @Nullable ExecutorService cleanupExecutor) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
        this.uploadSessionMapper = uploadSessionMapper;
        this.videoSummaryMapper = videoSummaryMapper;
        this.storageProvider = storageProvider;
        this.vectorIndexStore = vectorIndexStore;
        this.cleanupExecutor = cleanupExecutor;
    }

    private static ExecutorService createCleanupExecutor() {
        CustomizableThreadFactory threadFactory = new CustomizableThreadFactory("material-cleanup-");
        threadFactory.setDaemon(true);
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128), threadFactory);
    }

    @PreDestroy
    void stopCleanupExecutor() {
        if (cleanupExecutor == null) {
            return;
        }
        cleanupExecutor.shutdown();
        try {
            if (!cleanupExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                cleanupExecutor.shutdownNow();
            }
        } catch (InterruptedException exception) {
            cleanupExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Transactional
    public Material create(String type, String title) {
        return create(type, title, null);
    }

    @Transactional
    public Material create(String type, String title, Long userId) {
        return create(type, title, userId, null);
    }

    @Transactional
    public Material create(String type, String title, Long userId, String ocrPagesSpec) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("材料类型不能为空");
        }

        MaterialType materialType;
        try {
            materialType = MaterialType.valueOf(type);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("材料类型无效", exception);
        }

        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        if (title.codePointCount(0, title.length()) > 200) {
            throw new IllegalArgumentException("标题不能超过 200 个字符");
        }
        String normalizedSpec = PageRangeParser.normalizeAndValidateSyntax(ocrPagesSpec);

        Material material = new Material();
        material.setUserId(userId);
        material.setMaterialType(materialType);
        material.setTitle(title);
        material.setStatus("CREATED");
        material.setOcrPagesSpec(normalizedSpec);
        materialMapper.insert(material);
        return materialMapper.selectById(material.getId());
    }

    public List<Material> list() {
        return materialMapper.selectList(null);
    }

    public List<Material> list(Long userId) {
        return materialMapper.selectList(Wrappers.<Material>query().eq("user_id", userId));
    }

    public Optional<Material> findById(Long id) {
        return Optional.ofNullable(materialMapper.selectById(id));
    }

    public Optional<Material> findById(Long id, Long userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return findById(id).filter(material -> userId.equals(material.getUserId()));
    }

    public Material requireOwned(Long id, Long userId) {
        return findById(id, userId).orElseThrow(() -> new MaterialNotFoundException("材料不存在"));
    }

    @Transactional
    public void delete(Long id, Long userId) {
        requireOwned(id, userId);

        // 上传合并先锁会话，再更新材料。按相同顺序获取锁，再读取当前对象键。
        var uploadQuery = Wrappers.<UploadSession>lambdaQuery()
                .select(UploadSession::getUploadId)
                .eq(UploadSession::getMaterialId, id);
        if (localRowLockManager.supportsSelectForUpdate()) {
            uploadQuery.last("FOR UPDATE");
        }
        List<UploadSession> uploadSessions = uploadSessionMapper.selectList(uploadQuery);
        if (!localRowLockManager.supportsSelectForUpdate()) {
            for (UploadSession uploadSession : uploadSessions) {
                if (uploadSession != null && uploadSession.getUploadId() != null) {
                    localRowLockManager.lockRow("upload_session", uploadSession.getUploadId());
                }
            }
        }
        List<String> uploadIds = uploadSessions.stream().map(UploadSession::getUploadId)
                .filter(uploadId -> uploadId != null && !uploadId.isBlank()).toList();
        var materialQuery = Wrappers.<Material>lambdaQuery()
                .eq(Material::getId, id).eq(Material::getUserId, userId);
        if (localRowLockManager.supportsSelectForUpdate()) {
            materialQuery.last("FOR UPDATE");
        } else {
            localRowLockManager.lockRow("material", id);
        }
        Material material = materialMapper.selectOne(materialQuery);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在");
        }
        String objectKey = material.getObjectKey();

        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery().eq(MaterialBlock::getMaterialId, id));
        questionMapper.delete(Wrappers.<Question>lambdaQuery().eq(Question::getMaterialId, id));
        videoSegmentMapper.delete(Wrappers.<VideoSegment>lambdaQuery().eq(VideoSegment::getMaterialId, id));
        videoFrameMapper.delete(Wrappers.<VideoFrame>lambdaQuery().eq(VideoFrame::getMaterialId, id));
        uploadSessionMapper.delete(Wrappers.<UploadSession>lambdaQuery().eq(UploadSession::getMaterialId, id));
        // 删除总结时，外键级联清理其句子。
        videoSummaryMapper.delete(Wrappers.<VideoSummary>lambdaQuery().eq(VideoSummary::getMaterialId, id));
        if (materialMapper.deleteById(id) != 1) {
            throw new MaterialNotFoundException("材料不存在");
        }

        cleanupAfterCommit(id, () -> cleanupExternalResources(id, objectKey, uploadIds));
    }

    private void cleanupAfterCommit(Long id, Runnable cleanup) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            cleanup.run();
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            LOGGER.warn("材料 {} 的删除事务未启用同步，跳过外部资源清理", id);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (cleanupExecutor == null) {
                    cleanup.run();
                    return;
                }
                try {
                    cleanupExecutor.execute(cleanup);
                } catch (RuntimeException exception) {
                    LOGGER.warn("材料 {} 的外部资源清理任务入队失败", id, exception);
                }
            }
        });
    }

    private void cleanupExternalResources(Long id, String objectKey, List<String> uploadIds) {
        if (storageProvider != null) {
            if (objectKey != null && !objectKey.isBlank()) {
                attemptCleanup(id, "MinIO 对象 " + objectKey, () -> storageProvider.deleteObject(objectKey));
            }
            String materialPrefix = "materials/" + id + "/";
            attemptCleanup(id, "MinIO 前缀 " + materialPrefix, () -> storageProvider.deleteByPrefix(materialPrefix));
            for (String uploadId : uploadIds) {
                String uploadPrefix = "uploads/" + uploadId + "/";
                attemptCleanup(id, "MinIO 前缀 " + uploadPrefix, () -> storageProvider.deleteByPrefix(uploadPrefix));
            }
        }
        if (vectorIndexStore != null) {
            attemptCleanup(id, "向量索引", () -> vectorIndexStore.deleteByMaterial(id));
        }
    }

    private void attemptCleanup(Long id, String target, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Exception exception) {
            LOGGER.warn("清理材料 {} 的 {} 失败", id, target, exception);
        }
    }
}
