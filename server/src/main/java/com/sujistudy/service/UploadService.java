package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.entity.VideoSummary;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

import static com.sujistudy.service.MaterialPreprocessService.STATUS_PROCESSING;

@Service
public class UploadService {

    private static final String INIT = "INIT";
    private static final String DONE = "DONE";
    private static final String EXPIRED = "EXPIRED";
    private static final int DEFAULT_MAX_PARTS = 1000;
    private static final int DEFAULT_MAX_ACTIVE_SESSIONS = 5;
    private static final long DEFAULT_MAX_USER_STORAGE_BYTES = 5_368_709_120L;
    private static final long DEFAULT_EXPIRE_HOURS = 24L;
    private static final int PRESIGN_EXPIRY_SECONDS = 300;
    private static final int MAX_FILE_HASH_LENGTH = 128;
    private static final Logger LOGGER = LoggerFactory.getLogger(UploadService.class);
    private static final String SHARED_LOCK = "LOCK IN SHARE MODE";
    private static final String EXCLUSIVE_LOCK = "FOR UPDATE";

    private final MaterialMapper materialMapper;
    private final MaterialService materialService;
    private final UploadSessionMapper uploadSessionMapper;
    private final StorageProvider storageProvider;
    private TaskQueueGateway taskQueueGateway;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final VideoSummaryMapper videoSummaryMapper;
    private final UserMapper userMapper;
    private VideoEmphasisMapper videoEmphasisMapper;
    private final TransactionTemplate failureTransaction;
    private final int maxParts;
    private final int maxActiveSessions;
    private final long maxUserStorageBytes;
    private final long expireHours;
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();

    public UploadService(MaterialMapper materialMapper, MaterialService materialService, UploadSessionMapper uploadSessionMapper,
                         StorageProvider storageProvider, PreprocessProducer preprocessProducer,
                         MaterialBlockMapper materialBlockMapper, QuestionMapper questionMapper,
                         VideoSegmentMapper videoSegmentMapper, VideoFrameMapper videoFrameMapper,
                         VideoSummaryMapper videoSummaryMapper, PlatformTransactionManager transactionManager) {
        this(materialMapper, materialService, uploadSessionMapper, storageProvider, preprocessProducer,
                materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper, videoSummaryMapper,
                transactionManager, DEFAULT_MAX_PARTS, DEFAULT_MAX_ACTIVE_SESSIONS,
                DEFAULT_MAX_USER_STORAGE_BYTES, DEFAULT_EXPIRE_HOURS, null);
    }

    public UploadService(MaterialMapper materialMapper, MaterialService materialService, UploadSessionMapper uploadSessionMapper,
                         StorageProvider storageProvider, PreprocessProducer preprocessProducer,
                         MaterialBlockMapper materialBlockMapper, QuestionMapper questionMapper,
                         VideoSegmentMapper videoSegmentMapper, VideoFrameMapper videoFrameMapper,
                         VideoSummaryMapper videoSummaryMapper, PlatformTransactionManager transactionManager,
                         int maxParts, int maxActiveSessions, long maxUserStorageBytes, long expireHours) {
        this(materialMapper, materialService, uploadSessionMapper, storageProvider, preprocessProducer,
                materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper, videoSummaryMapper,
                transactionManager, maxParts, maxActiveSessions, maxUserStorageBytes, expireHours, null);
    }

    @Autowired
    public UploadService(MaterialMapper materialMapper, MaterialService materialService, UploadSessionMapper uploadSessionMapper,
                         StorageProvider storageProvider, @Nullable PreprocessProducer preprocessProducer,
                         MaterialBlockMapper materialBlockMapper, QuestionMapper questionMapper,
                         VideoSegmentMapper videoSegmentMapper, VideoFrameMapper videoFrameMapper,
                         VideoSummaryMapper videoSummaryMapper, PlatformTransactionManager transactionManager,
                         @Value("${SUJISTUDY_UPLOAD_MAX_PARTS:1000}") int maxParts,
                         @Value("${SUJISTUDY_UPLOAD_MAX_ACTIVE_SESSIONS:5}") int maxActiveSessions,
                         @Value("${SUJISTUDY_USER_MAX_STORAGE_BYTES:5368709120}") long maxUserStorageBytes,
                         @Value("${SUJISTUDY_UPLOAD_EXPIRE_HOURS:24}") long expireHours,
                         @Autowired(required = false) UserMapper userMapper) {
        this(materialMapper, materialService, uploadSessionMapper, storageProvider,
                preprocessProducer == null ? null : TaskQueueGateway.preprocessOnly(preprocessProducer),
                materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper, videoSummaryMapper,
                transactionManager, maxParts, maxActiveSessions, maxUserStorageBytes, expireHours, userMapper);
    }

    private UploadService(MaterialMapper materialMapper, MaterialService materialService, UploadSessionMapper uploadSessionMapper,
                          StorageProvider storageProvider, @Nullable TaskQueueGateway taskQueueGateway,
                          MaterialBlockMapper materialBlockMapper, QuestionMapper questionMapper,
                          VideoSegmentMapper videoSegmentMapper, VideoFrameMapper videoFrameMapper,
                          VideoSummaryMapper videoSummaryMapper, PlatformTransactionManager transactionManager,
                          int maxParts, int maxActiveSessions, long maxUserStorageBytes, long expireHours,
                          @Nullable UserMapper userMapper) {
        this.materialMapper = materialMapper;
        this.materialService = materialService;
        this.uploadSessionMapper = uploadSessionMapper;
        this.storageProvider = storageProvider;
        this.taskQueueGateway = taskQueueGateway;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
        this.videoSummaryMapper = videoSummaryMapper;
        this.userMapper = userMapper;
        this.failureTransaction = new TransactionTemplate(transactionManager);
        this.failureTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.maxParts = maxParts;
        this.maxActiveSessions = maxActiveSessions;
        this.maxUserStorageBytes = maxUserStorageBytes;
        this.expireHours = expireHours;
    }

    @Autowired(required = false)
    void setVideoEmphasisMapper(VideoEmphasisMapper videoEmphasisMapper) {
        this.videoEmphasisMapper = videoEmphasisMapper;
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Transactional
    public UploadSession createSession(Long materialId, int totalParts, Long userId) {
        return createSession(materialId, totalParts, userId, null, null);
    }

    @Transactional
    public UploadSession createSession(Long materialId, int totalParts, Long userId, String fileHash, Long fileSize) {
        if (totalParts <= 0) {
            throw new IllegalArgumentException("总分片数必须大于 0");
        }
        if (maxParts > 0 && totalParts > maxParts) {
            throw new IllegalArgumentException("单次上传分片数不能超过 " + maxParts);
        }
        String normalizedHash = normalizeFileHash(fileHash);
        if (normalizedHash != null && normalizedHash.length() > MAX_FILE_HASH_LENGTH) {
            throw new IllegalArgumentException("文件指纹长度不能超过 " + MAX_FILE_HASH_LENGTH);
        }
        if (fileSize != null && fileSize < 0) {
            throw new IllegalArgumentException("文件大小不能为负数");
        }
        materialService.requireOwned(materialId, userId);
        Long duplicateId = normalizedHash == null || !normalizedHash.startsWith("zip-sha256:") || fileSize == null ? null
                : uploadSessionMapper.findDuplicateMaterial(userId, normalizedHash, fileSize, materialId);
        if (duplicateId != null) {
            throw new DuplicateMaterialException(duplicateId);
        }
        if (userMapper != null && userId != null) {
            if (localRowLockManager.supportsSelectForUpdate()) {
                userMapper.lockById(userId);
            } else {
                localRowLockManager.lockRow("user", userId);
                userMapper.selectIdById(userId);
            }
        }
        enforceUserUploadLimits(userId, materialId);

        String uploadId = storageProvider.initMultipart(null);
        UploadSession session = new UploadSession();
        session.setUploadId(uploadId);
        session.setMaterialId(materialId);
        session.setTotalParts(totalParts);
        session.setDoneParts(0);
        session.setStatus(INIT);
        session.setFileHash(normalizedHash);
        session.setFileSize(fileSize);
        session.setCreatedAt(LocalDateTime.now());
        uploadSessionMapper.insert(session);
        return session;
    }

    @Transactional(readOnly = true)
    public UploadSession verifyResume(String uploadId, String fileHash, Long fileSize, Long userId) {
        UploadSession session = requireSession(uploadId, userId, null);
        String expectedHash = session.getFileHash();
        if (expectedHash != null && !expectedHash.equalsIgnoreCase(normalizeFileHash(fileHash))) {
            throw new UploadFingerprintConflictException("文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。");
        }
        Long expectedSize = session.getFileSize();
        if (expectedSize != null && !expectedSize.equals(fileSize)) {
            throw new UploadFingerprintConflictException("文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。");
        }
        return session;
    }

    @Transactional(readOnly = true)
    public PresignedPart presignPart(String uploadId, int partNo, String fileHash, Long fileSize,
                                     Long partSize, Long userId) {
        UploadSession session = verifyResume(uploadId, fileHash, fileSize, userId);
        if (DONE.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已完成");
        }
        if (EXPIRED.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已过期，请重新初始化上传");
        }
        if (partNo < 1 || partNo > session.getTotalParts()) {
            throw new IllegalArgumentException("分片号必须在 1 到 " + session.getTotalParts() + " 之间");
        }
        if (userId != null && maxUserStorageBytes > 0) {
            long incomingBytes = partSize == null ? 0L : Math.max(0L, partSize);
            enforceStorageQuota(userId, session.getMaterialId(), session.getUploadId(), incomingBytes, false);
        }
        Optional<String> url = storageProvider.presignPartUrl(session.getUploadId(), partNo,
                Duration.ofSeconds(PRESIGN_EXPIRY_SECONDS));
        if (url.isEmpty()) {
            throw new UploadPresignUnsupportedException("未开启 MinIO 预签名直传");
        }
        return new PresignedPart(url.get(), PRESIGN_EXPIRY_SECONDS, partNo);
    }

    @Transactional(readOnly = true)
    public PresignedParts presignParts(String uploadId, List<Integer> partNos, String fileHash, Long fileSize,
                                       Long partSize, Long userId) {
        if (partNos == null || partNos.isEmpty()) {
            throw new IllegalArgumentException("请指定需要签发预签名地址的分片号");
        }
        UploadSession session = verifyResume(uploadId, fileHash, fileSize, userId);
        if (DONE.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已完成");
        }
        if (EXPIRED.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已过期，请重新初始化上传");
        }
        if (userId != null && maxUserStorageBytes > 0) {
            long incomingBytes = partSize == null ? 0L : Math.max(0L, partSize);
            enforceStorageQuota(userId, session.getMaterialId(), session.getUploadId(), incomingBytes, false);
        }
        List<Integer> sortedParts = partNos.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        if (sortedParts.isEmpty()) {
            throw new IllegalArgumentException("请指定需要签发预签名地址的分片号");
        }
        List<PresignedPart> parts = new java.util.ArrayList<>();
        for (Integer partNo : sortedParts) {
            if (partNo < 1 || partNo > session.getTotalParts()) {
                throw new IllegalArgumentException("分片号必须在 1 到 " + session.getTotalParts() + " 之间");
            }
            Optional<String> url = storageProvider.presignPartUrl(session.getUploadId(), partNo,
                    Duration.ofSeconds(PRESIGN_EXPIRY_SECONDS));
            if (url.isEmpty()) {
                throw new UploadPresignUnsupportedException("未开启 MinIO 预签名直传");
            }
            parts.add(new PresignedPart(url.get(), PRESIGN_EXPIRY_SECONDS, partNo));
        }
        return new PresignedParts(PRESIGN_EXPIRY_SECONDS, List.copyOf(parts));
    }

    @Transactional
    public void uploadPart(String uploadId, int partNo, InputStream in, long size, String contentType, Long userId) {
        // 与合并使用同一会话锁，避免并行分片写入后同时将共享锁升级为排他锁。
        UploadSession session = requireSession(uploadId, userId, EXCLUSIVE_LOCK);
        if (DONE.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已完成");
        }
        if (EXPIRED.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已过期，请重新初始化上传");
        }
        if (partNo < 1 || partNo > session.getTotalParts()) {
            throw new IllegalArgumentException("分片号必须在 1 到 " + session.getTotalParts() + " 之间");
        }
        if (size > 0 && maxUserStorageBytes > 0 && userId != null) {
            enforceStorageQuota(userId, session.getMaterialId(), session.getUploadId(), size, false);
        }
        storageProvider.uploadPart(session.getUploadId(), partNo, in, size, contentType);
        int doneParts = storedParts(session.getUploadId(), session.getTotalParts()).size();
        uploadSessionMapper.updateDoneParts(session.getUploadId(), doneParts);
    }

    @Transactional
    public String complete(String uploadId, Long userId) {
        // 合并前等待正在写入的分片，并阻止新的分片写入。
        UploadSession session = requireSession(uploadId, userId, EXCLUSIVE_LOCK);
        if (DONE.equals(session.getStatus())) {
            return session.getObjectKey();
        }
        if (EXPIRED.equals(session.getStatus())) {
            throw new IllegalArgumentException("上传会话已过期，请重新初始化上传");
        }

        int totalParts = session.getTotalParts();
        String sessionId = session.getUploadId();
        requireAllParts(storageProvider.listParts(sessionId), totalParts);
        Long materialId = session.getMaterialId();
        if (maxUserStorageBytes > 0 && userId != null) {
            enforceStorageQuota(userId, materialId, sessionId, 0L, true);
        }
        String objectKey = "materials/" + materialId + "/" + sessionId;
        String completedKey = storageProvider.complete(sessionId, objectKey, totalParts);

        if (materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getObjectKey, completedKey)
                .set(Material::getStatus, STATUS_PROCESSING)
                .set(Material::getPreprocessStage, null)
                .set(Material::getPreprocessError, null)
                .set(Material::getPreprocessAttempt, 0)) != 1) {
            throw new IllegalArgumentException("材料不存在");
        }
        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery().eq(MaterialBlock::getMaterialId, materialId));
        questionMapper.delete(Wrappers.<Question>lambdaQuery().eq(Question::getMaterialId, materialId));
        videoSegmentMapper.delete(Wrappers.<VideoSegment>lambdaQuery().eq(VideoSegment::getMaterialId, materialId));
        videoFrameMapper.delete(Wrappers.<VideoFrame>lambdaQuery().eq(VideoFrame::getMaterialId, materialId));
        // 删除总结时，外键级联清理其句子。
        videoSummaryMapper.delete(Wrappers.<VideoSummary>lambdaQuery().eq(VideoSummary::getMaterialId, materialId));
        if (videoEmphasisMapper != null) {
            // 删除课堂重点时，外键级联清理其明细。
            videoEmphasisMapper.delete(Wrappers.<VideoEmphasis>lambdaQuery()
                    .eq(VideoEmphasis::getMaterialId, materialId));
        }

        session.setObjectKey(completedKey);
        session.setStatus(DONE);
        session.setDoneParts(totalParts);
        if (uploadSessionMapper.updateById(session) != 1) {
            throw new IllegalStateException("更新上传会话失败");
        }
        publishPreprocessAfterCommit(materialId, completedKey);
        return completedKey;
    }

    private void publishPreprocessAfterCommit(Long materialId, String objectKey) {
        PreprocessMessage message = new PreprocessMessage(materialId);
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishPreprocess(message, objectKey);
                }
            });
        } else {
            publishPreprocess(message, objectKey);
        }
    }

    private void publishPreprocess(PreprocessMessage message, String objectKey) {
        try {
            if (taskQueueGateway == null) {
                throw new IllegalStateException("预处理任务队列未初始化");
            }
            taskQueueGateway.enqueuePreprocess(message.materialId());
        } catch (RuntimeException exception) {
            LOGGER.error("材料 {} 预处理入队失败", message.materialId(), exception);
            // afterCommit 期间原事务资源仍绑定，需要开启新事务持久化失败状态。
            failureTransaction.executeWithoutResult(transaction -> materialMapper.update(null,
                    MaterialPreprocessService.enqueueFailureUpdate(message.materialId())
                            .eq(Material::getObjectKey, objectKey)));
        }
    }

    @Transactional
    public UploadStatus status(String uploadId, Long userId) {
        UploadSession session = requireSession(uploadId, userId, SHARED_LOCK);
        // 合并完成后临时分片会清理，使用会话已保存的完成数量。
        if (DONE.equals(session.getStatus())) {
            return new UploadStatus(session.getUploadId(), session.getMaterialId(), session.getTotalParts(),
                    session.getDoneParts(), session.getStatus());
        }
        List<Integer> uploadedParts = storedParts(session.getUploadId(), session.getTotalParts());
        return new UploadStatus(session.getUploadId(), session.getMaterialId(), session.getTotalParts(),
                uploadedParts.size(), session.getStatus(), uploadedParts);
    }

    public List<ActiveUpload> listActiveUploads(Long userId) {
        return uploadSessionMapper.selectActiveByUserId(userId).stream().map(session -> {
            List<Integer> uploadedParts = List.of();
            int doneParts = Math.min(session.totalParts(), session.doneParts());
            try {
                uploadedParts = storedParts(session.uploadId(), session.totalParts());
                doneParts = uploadedParts.size();
            } catch (RuntimeException exception) {
                // 列表仍可展示上次落库进度。续传前必须从会话详情读取实际分片号。
                LOGGER.warn("读取上传会话 {} 的已传分片失败", session.uploadId(), exception);
            }
            return new ActiveUpload(session.uploadId(), session.materialId(), session.materialTitle(),
                    session.materialType(), session.totalParts(), doneParts, uploadedParts, session.createdAt());
        }).toList();
    }

    private List<Integer> storedParts(String uploadId, int totalParts) {
        return storageProvider.listParts(uploadId).stream()
                .filter(partNo -> partNo >= 1 && partNo <= totalParts)
                .distinct().sorted().toList();
    }

    @Scheduled(fixedDelayString = "${SUJISTUDY_UPLOAD_CLEANUP_INTERVAL_MS:3600000}")
    public void scheduleExpiredSessionCleanup() {
        cleanupExpiredSessions();
    }

    public int cleanupExpiredSessions() {
        if (expireHours <= 0) {
            return 0;
        }
        LocalDateTime cutoff = LocalDateTime.now().minusHours(expireHours);
        List<UploadSession> expired = uploadSessionMapper.selectList(Wrappers.<UploadSession>lambdaQuery()
                .eq(UploadSession::getStatus, INIT)
                .lt(UploadSession::getCreatedAt, cutoff));
        if (expired == null || expired.isEmpty()) {
            return 0;
        }
        int cleaned = 0;
        for (UploadSession session : expired) {
            if (session == null) {
                continue;
            }
            var condition = Wrappers.<UploadSession>lambdaUpdate()
                    .eq(UploadSession::getStatus, INIT)
                    .set(UploadSession::getStatus, EXPIRED);
            if (session.getId() != null) {
                condition.eq(UploadSession::getId, session.getId());
            } else {
                condition.eq(UploadSession::getUploadId, session.getUploadId());
            }
            if (uploadSessionMapper.update(null, condition) != 1) {
                continue;
            }
            try {
                storageProvider.abortMultipart(session.getUploadId());
            } catch (RuntimeException exception) {
                LOGGER.warn("清理过期上传会话 {} 的临时分片失败", session.getUploadId(), exception);
            }
            cleaned++;
        }
        if (cleaned > 0) {
            LOGGER.info("已清理 {} 个过期未完成上传会话", cleaned);
        }
        return cleaned;
    }

    private void enforceUserUploadLimits(Long userId, Long currentMaterialId) {
        if (userId == null) {
            return;
        }
        List<Material> userMaterials = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .eq(Material::getUserId, userId));
        if (userMaterials == null || userMaterials.isEmpty()) {
            return;
        }
        List<UploadSession> activeSessions = listActiveSessions(userMaterials);
        if (maxActiveSessions > 0 && activeSessions.size() >= maxActiveSessions) {
            throw new IllegalArgumentException("同时进行的上传任务过多，请先完成或等待过期清理");
        }
        if (maxUserStorageBytes > 0) {
            long usedBytes = calculateUsedStorageBytes(userMaterials, activeSessions, currentMaterialId, null);
            if (usedBytes >= maxUserStorageBytes) {
                throw new IllegalArgumentException("用户存储空间已达上限，请清理部分材料后再上传");
            }
        }
    }

    private void enforceStorageQuota(Long userId, Long currentMaterialId, String currentUploadId,
                                     long incomingBytes, boolean allowExactLimit) {
        if (maxUserStorageBytes <= 0) {
            return;
        }
        List<Material> userMaterials = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .eq(Material::getUserId, userId));
        List<UploadSession> activeSessions = (userMaterials == null || userMaterials.isEmpty())
                ? List.of() : listActiveSessions(userMaterials);
        long usedBytes = calculateUsedStorageBytes(userMaterials, activeSessions, currentMaterialId, currentUploadId);
        if (allowExactLimit) {
            if (usedBytes > maxUserStorageBytes) {
                throw new IllegalArgumentException("用户存储空间已达上限，请清理部分材料后再上传");
            }
            return;
        }
        if (usedBytes >= maxUserStorageBytes || incomingBytes > maxUserStorageBytes - usedBytes) {
            throw new IllegalArgumentException("用户存储空间已达上限，请清理部分材料后再上传");
        }
    }

    private List<UploadSession> listActiveSessions(List<Material> userMaterials) {
        List<Long> materialIds = userMaterials.stream()
                .map(Material::getId)
                .filter(Objects::nonNull)
                .toList();
        if (materialIds.isEmpty()) {
            return List.of();
        }
        List<UploadSession> sessions = uploadSessionMapper.selectList(Wrappers.<UploadSession>lambdaQuery()
                .in(UploadSession::getMaterialId, materialIds)
                .eq(UploadSession::getStatus, INIT));
        return sessions == null ? List.of() : sessions;
    }

    private long calculateUsedStorageBytes(List<Material> userMaterials, List<UploadSession> activeSessions,
                                           Long excludedMaterialId, String currentUploadId) {
        long total = 0L;
        if (userMaterials != null) {
            for (Material material : userMaterials) {
                if (material == null || (excludedMaterialId != null && excludedMaterialId.equals(material.getId()))) {
                    continue;
                }
                if (material.getLocalSourcePath() != null && !material.getLocalSourcePath().isBlank()) {
                    continue;
                }
                String objectKey = material.getObjectKey();
                if (objectKey == null || objectKey.isBlank()) {
                    continue;
                }
                total = saturatingAdd(total, safeObjectSize(objectKey));
            }
        }
        Set<String> initUploadIds = new LinkedHashSet<>();
        if (activeSessions != null) {
            for (UploadSession active : activeSessions) {
                if (active != null && active.getUploadId() != null && !active.getUploadId().isBlank()) {
                    initUploadIds.add(active.getUploadId());
                }
            }
        }
        if (currentUploadId != null && !currentUploadId.isBlank()) {
            initUploadIds.add(currentUploadId);
        }
        for (String uploadId : initUploadIds) {
            total = saturatingAdd(total, safeUploadedPartsSize(uploadId));
        }
        return total;
    }

    private static long saturatingAdd(long total, long delta) {
        if (delta <= 0) {
            return total;
        }
        return total > Long.MAX_VALUE - delta ? Long.MAX_VALUE : total + delta;
    }

    private long safeUploadedPartsSize(String uploadId) {
        try {
            return Math.max(0L, storageProvider.uploadedPartsSize(uploadId));
        } catch (RuntimeException exception) {
            LOGGER.debug("读取上传会话 {} 已传分片大小失败，按 0 计入配额", uploadId, exception);
            return 0L;
        }
    }

    private long safeObjectSize(String objectKey) {
        try {
            return Math.max(0L, storageProvider.objectSize(objectKey));
        } catch (RuntimeException exception) {
            LOGGER.debug("读取材料对象 {} 大小失败，按 0 计入配额", objectKey, exception);
            return 0L;
        }
    }

    private UploadSession requireSession(String uploadId, Long userId, String lockClause) {
        boolean exclusive = EXCLUSIVE_LOCK.equals(lockClause);
        if (exclusive && !localRowLockManager.supportsSelectForUpdate()) {
            localRowLockManager.lockRow("upload_session", uploadId);
        }
        var query = Wrappers.<UploadSession>lambdaQuery()
                .eq(UploadSession::getUploadId, uploadId);
        if (lockClause != null && localRowLockManager.supportsSelectForUpdate()) {
            query.last(lockClause);
        }
        UploadSession session = uploadSessionMapper.selectOne(query);
        if (session == null) {
            throw new IllegalArgumentException("上传会话不存在");
        }
        materialService.requireOwned(session.getMaterialId(), userId);
        return session;
    }

    private static String normalizeFileHash(String fileHash) {
        if (fileHash == null) {
            return null;
        }
        String trimmed = fileHash.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void requireAllParts(List<Integer> parts, int totalParts) {
        StringJoiner missingParts = new StringJoiner(", ");
        long nextPart = 1;
        for (int partNo : parts) {
            if (partNo > totalParts) {
                break;
            }
            if (nextPart < partNo) {
                addMissingRange(missingParts, nextPart, partNo - 1);
            }
            nextPart = (long) partNo + 1;
        }
        if (nextPart <= totalParts) {
            addMissingRange(missingParts, nextPart, totalParts);
        }
        if (missingParts.length() > 0) {
            throw new IllegalArgumentException("缺少分片：" + missingParts);
        }
    }

    private void addMissingRange(StringJoiner missingParts, long first, int last) {
        missingParts.add(first == last ? Long.toString(first) : first + "-" + last);
    }

    public record UploadStatus(String uploadId, Long materialId, int totalParts, int doneParts, String status,
                               List<Integer> uploadedParts) {
        public UploadStatus(String uploadId, Long materialId, int totalParts, int doneParts, String status) {
            this(uploadId, materialId, totalParts, doneParts, status, List.of());
        }
    }

    public record ActiveUpload(String uploadId, Long materialId, String materialTitle, MaterialType materialType,
                               int totalParts, int doneParts, List<Integer> uploadedParts, LocalDateTime createdAt) {
    }

    public record PresignedPart(String url, int expiresInSeconds, int partNo) {
    }

    public record PresignedParts(int expiresInSeconds, List<PresignedPart> parts) {
    }
}
