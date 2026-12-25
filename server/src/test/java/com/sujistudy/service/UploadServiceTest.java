package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.entity.VideoSummary;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.UploadSessionMapper.ActiveSession;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UploadServiceTest {
    private static final long USER_ID = 7L;
    private static final long MATERIAL_ID = 1L;
    private static final String UPLOAD_ID = "upload-1";

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final UploadSessionMapper uploadSessionMapper = mock(UploadSessionMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final PreprocessProducer preprocessProducer = mock(PreprocessProducer.class);
    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final QuestionMapper questionMapper = mock(QuestionMapper.class);
    private final VideoSegmentMapper videoSegmentMapper = mock(VideoSegmentMapper.class);
    private final VideoFrameMapper videoFrameMapper = mock(VideoFrameMapper.class);
    private final VideoSummaryMapper videoSummaryMapper = mock(VideoSummaryMapper.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final UploadService service = new UploadService(materialMapper, new MaterialService(materialMapper),
            uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
            videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager);
    private final Material material = new Material();
    private final UploadSession session = new UploadSession();

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        for (Class<?> entity : List.of(Material.class, MaterialBlock.class, Question.class,
                UploadSession.class, VideoSegment.class, VideoFrame.class, VideoSummary.class,
                VideoEmphasis.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }

        material.setId(MATERIAL_ID);
        material.setUserId(USER_ID);
        material.setStatus("CREATED");
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);

        session.setId(1L);
        session.setMaterialId(MATERIAL_ID);
        session.setUploadId(UPLOAD_ID);
        session.setTotalParts(2);
        session.setDoneParts(0);
        session.setStatus("INIT");
        when(uploadSessionMapper.selectOne(any())).thenReturn(session);
    }

    @Test
    void reportsStoredPartsWhenUploadResumes() {
        List<Integer> storedParts = new ArrayList<>(List.of(1));
        when(storageProvider.listParts(UPLOAD_ID)).thenAnswer(call -> List.copyOf(storedParts));
        var part = new ByteArrayInputStream(new byte[]{2});
        String contentType = "application/octet-stream";
        doAnswer(call -> {
            storedParts.add(call.getArgument(1));
            return null;
        }).when(storageProvider).uploadPart(UPLOAD_ID, 2, part, 1L, contentType);

        var before = service.status(UPLOAD_ID, USER_ID);
        assertEquals(1, before.doneParts());
        assertEquals(2, before.totalParts());
        assertEquals("INIT", before.status());
        assertEquals(List.of(1), before.uploadedParts());

        service.uploadPart(UPLOAD_ID, 2, part, 1L, contentType, USER_ID);

        var order = inOrder(storageProvider, uploadSessionMapper);
        order.verify(storageProvider).uploadPart(UPLOAD_ID, 2, part, 1L, contentType);
        order.verify(storageProvider).listParts(UPLOAD_ID);
        order.verify(uploadSessionMapper).updateDoneParts(UPLOAD_ID, 2);
        var after = service.status(UPLOAD_ID, USER_ID);
        assertEquals(2, after.doneParts());
        assertEquals(List.of(1, 2), after.uploadedParts());
    }

    @Test
    void persistsAtMostTheTotalAndReturnsOnlyValidPartNumbersInOrder() {
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(3, 2, 1));

        service.uploadPart(UPLOAD_ID, 2, new ByteArrayInputStream(new byte[]{2}), 1L,
                "application/octet-stream", USER_ID);

        verify(uploadSessionMapper).updateDoneParts(UPLOAD_ID, 2);
        assertEquals(List.of(1, 2), service.status(UPLOAD_ID, USER_ID).uploadedParts());
    }

    @Test
    void doesNotUpdateProgressWhenPartIsNotStored() {
        var part = new ByteArrayInputStream(new byte[]{1});
        String contentType = "application/octet-stream";
        doThrow(new IllegalStateException("MinIO unavailable"))
                .when(storageProvider).uploadPart(UPLOAD_ID, 1, part, 1L, contentType);

        assertThrows(IllegalStateException.class,
                () -> service.uploadPart(UPLOAD_ID, 1, part, 1L, contentType, USER_ID));

        verify(uploadSessionMapper, never()).updateDoneParts(anyString(), anyInt());
        verify(storageProvider, never()).listParts(anyString());
    }

    @Test
    void listsActiveUploadsWithLivePartNumbersAndPersistedCountWhenStorageIsUnavailable() {
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 3, 10, 0);
        when(uploadSessionMapper.selectActiveByUserId(USER_ID)).thenReturn(List.of(
                new ActiveSession(UPLOAD_ID, MATERIAL_ID, "期末复习", MaterialType.LECTURE_PDF, 4, 1, createdAt),
                new ActiveSession("upload-2", 2L, "课程录像", MaterialType.VIDEO, 6, 3, createdAt)));
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(4, 2));
        when(storageProvider.listParts("upload-2")).thenThrow(new IllegalStateException("MinIO unavailable"));

        assertEquals(List.of(
                new UploadService.ActiveUpload(UPLOAD_ID, MATERIAL_ID, "期末复习", MaterialType.LECTURE_PDF,
                        4, 2, List.of(2, 4), createdAt),
                new UploadService.ActiveUpload("upload-2", 2L, "课程录像", MaterialType.VIDEO,
                        6, 3, List.of(), createdAt)), service.listActiveUploads(USER_ID));
        assertTrue(service.listActiveUploads(8L).isEmpty());
        verify(uploadSessionMapper).selectActiveByUserId(8L);
    }

    @Test
    void rejectsCompletionWhenPartIsMissing() {
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(1));

        var exception = assertThrows(IllegalArgumentException.class, () -> service.complete(UPLOAD_ID, USER_ID));

        assertEquals("缺少分片：2", exception.getMessage());
        verify(storageProvider, never()).complete(any(), any(), anyInt());
        verify(materialMapper, never()).update(any(), any());
        verify(uploadSessionMapper, never()).updateById(any(UploadSession.class));
        verifyNoInteractions(materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper, videoSummaryMapper);
        assertEquals("CREATED", material.getStatus());
    }

    @Test
    void completesReplacementAndClearsOldArtifactsBeforePublishing() {
        material.setObjectKey("stored/previous-upload");
        material.setStatus("READY");
        String requestedKey = "materials/1/upload-1";
        String completedKey = "stored/upload-1";
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(1, 2));
        when(storageProvider.complete(UPLOAD_ID, requestedKey, 2)).thenReturn(completedKey);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        when(uploadSessionMapper.updateById(any(UploadSession.class))).thenReturn(1);

        assertEquals(completedKey, service.complete(UPLOAD_ID, USER_ID));

        verify(storageProvider).complete(UPLOAD_ID, requestedKey, 2);
        var materialUpdate = captureMaterialUpdates(1).get(0);
        assertThat(materialUpdate.getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(completedKey, "PROCESSING", null, null, 0);
        assertThat(materialUpdate.getSqlSegment()).contains("id =");
        assertThat(materialUpdate.getParamNameValuePairs()).containsValue(MATERIAL_ID);

        var sessionUpdate = ArgumentCaptor.forClass(UploadSession.class);
        verify(uploadSessionMapper).updateById(sessionUpdate.capture());
        UploadSession completedSession = sessionUpdate.getValue();
        assertEquals(session.getId(), completedSession.getId());
        assertEquals(completedKey, completedSession.getObjectKey());
        assertEquals("DONE", completedSession.getStatus());
        assertEquals(2, completedSession.getTotalParts());
        assertEquals(completedSession.getTotalParts(), completedSession.getDoneParts());
        var order = inOrder(materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper,
                videoSummaryMapper, preprocessProducer);
        order.verify(materialBlockMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(questionMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(videoSegmentMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(videoFrameMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(videoSummaryMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(preprocessProducer).publish(new PreprocessMessage(MATERIAL_ID));
    }

    @Test
    void publishFailureAfterCommitRecordsFailedInANewTransaction() {
        String completedKey = "stored/upload-1";
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(1, 2));
        when(storageProvider.complete(UPLOAD_ID, "materials/1/upload-1", 2)).thenReturn(completedKey);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        when(uploadSessionMapper.updateById(any(UploadSession.class))).thenReturn(1);
        var failureTransaction = new SimpleTransactionStatus();
        when(transactionManager.getTransaction(any())).thenReturn(failureTransaction);
        doThrow(new IllegalStateException("RabbitMQ unavailable"))
                .when(preprocessProducer).publish(new PreprocessMessage(MATERIAL_ID));

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals(completedKey, service.complete(UPLOAD_ID, USER_ID));
            verifyNoInteractions(preprocessProducer, transactionManager);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            assertEquals("DONE", session.getStatus());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        var failureUpdate = captureMaterialUpdates(2).get(1);
        assertThat(failureUpdate.getSqlSet()).contains("status", "preprocess_error");
        assertThat(failureUpdate.getParamNameValuePairs().values())
                .containsExactlyInAnyOrder("FAILED", "预处理入队失败，请重试");
        assertThat(failureUpdate.getSqlSegment()).contains("object_key =");
        assertThat(failureUpdate.getParamNameValuePairs()).containsValue(completedKey);
        verify(transactionManager).getTransaction(argThat(definition ->
                definition.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
        verify(transactionManager).commit(failureTransaction);
    }

    @Test
    void completesReplacementAndClearsOldEmphasisWhenMapperAvailable() {
        VideoEmphasisMapper emphasisMapper = mock(VideoEmphasisMapper.class);
        service.setVideoEmphasisMapper(emphasisMapper);
        String requestedKey = "materials/1/upload-1";
        String completedKey = "stored/upload-1";
        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(1, 2));
        when(storageProvider.complete(UPLOAD_ID, requestedKey, 2)).thenReturn(completedKey);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        when(uploadSessionMapper.updateById(any(UploadSession.class))).thenReturn(1);

        assertEquals(completedKey, service.complete(UPLOAD_ID, USER_ID));

        var order = inOrder(videoSummaryMapper, emphasisMapper, preprocessProducer);
        order.verify(videoSummaryMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(emphasisMapper).delete(argThat(UploadServiceTest::scopedToMaterial));
        order.verify(preprocessProducer).publish(new PreprocessMessage(MATERIAL_ID));
    }

    @Test
    void returnsStoredCompletionWithoutAccessingStorage() {
        String completedKey = "stored/upload-1";
        session.setObjectKey(completedKey);
        session.setStatus("DONE");
        session.setDoneParts(2);

        assertEquals(completedKey, service.complete(UPLOAD_ID, USER_ID));
        var status = service.status(UPLOAD_ID, USER_ID);

        assertEquals("DONE", status.status());
        assertEquals(2, status.doneParts());
        assertTrue(status.uploadedParts().isEmpty());
        verifyNoInteractions(storageProvider);
        verifyNoInteractions(preprocessProducer);
        verify(materialMapper, never()).update(any(), any());
        verify(uploadSessionMapper, never()).updateById(any(UploadSession.class));
        verifyNoInteractions(materialBlockMapper, questionMapper, videoSegmentMapper, videoFrameMapper, videoSummaryMapper);
    }

    @Test
    void cannotReadOrCompleteAnotherUsersUploadSession() {
        material.setUserId(8L);

        assertThrows(MaterialNotFoundException.class, () -> service.status(UPLOAD_ID, USER_ID));
        assertThrows(MaterialNotFoundException.class, () -> service.complete(UPLOAD_ID, USER_ID));

        verifyNoInteractions(storageProvider);
    }

    @Test
    void rejectsExcessivePartsActiveSessionsAndUserStorageQuota() {
        UserMapper userMapper = mock(UserMapper.class);
        var limited = new UploadService(materialMapper, new MaterialService(materialMapper),
                uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager,
                10, 2, 1000L, 24L, userMapper);

        var tooManyParts = assertThrows(IllegalArgumentException.class,
                () -> limited.createSession(MATERIAL_ID, 11, USER_ID));
        assertEquals("单次上传分片数不能超过 10", tooManyParts.getMessage());

        Material existing = new Material();
        existing.setId(9L);
        existing.setUserId(USER_ID);
        existing.setObjectKey("materials/9/existing");
        when(materialMapper.selectList(any())).thenReturn(List.of(material, existing));
        UploadSession active1 = new UploadSession();
        active1.setUploadId("u1");
        UploadSession active2 = new UploadSession();
        active2.setUploadId("u2");
        when(uploadSessionMapper.selectList(any())).thenReturn(List.of(active1, active2));

        var tooManySessions = assertThrows(IllegalArgumentException.class,
                () -> limited.createSession(MATERIAL_ID, 2, USER_ID));
        assertTrue(tooManySessions.getMessage().contains("同时进行的上传任务过多"));
        verify(userMapper).lockById(USER_ID);

        when(uploadSessionMapper.selectList(any())).thenReturn(List.of(active1));
        when(storageProvider.objectSize("materials/9/existing")).thenReturn(1000L);
        var quotaExceeded = assertThrows(IllegalArgumentException.class,
                () -> limited.createSession(MATERIAL_ID, 2, USER_ID));
        assertTrue(quotaExceeded.getMessage().contains("存储空间已达上限"));

        when(storageProvider.objectSize("materials/9/existing")).thenReturn(900L);
        var partExceeded = assertThrows(IllegalArgumentException.class,
                () -> limited.uploadPart(UPLOAD_ID, 1, new ByteArrayInputStream(new byte[200]), 200L,
                        "application/octet-stream", USER_ID));
        assertTrue(partExceeded.getMessage().contains("存储空间已达上限"));

        when(storageProvider.objectSize("materials/9/existing")).thenReturn(500L);
        when(storageProvider.initMultipart(null)).thenReturn("upload-new");
        UploadSession created = limited.createSession(MATERIAL_ID, 2, USER_ID);
        assertEquals("upload-new", created.getUploadId());
        verify(uploadSessionMapper).insert(any(UploadSession.class));
    }

    @Test
    void enforcesCumulativePartsQuotaInUploadPartAndComplete() {
        var limited = new UploadService(materialMapper, new MaterialService(materialMapper),
                uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager,
                10, 5, 1000L, 24L, null);
        when(materialMapper.selectList(any())).thenReturn(List.of(material));
        when(uploadSessionMapper.selectList(any())).thenReturn(List.of(session));

        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(0L);
        limited.uploadPart(UPLOAD_ID, 1, new ByteArrayInputStream(new byte[600]), 600L,
                "application/octet-stream", USER_ID);

        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(600L);
        var cumulativeExceeded = assertThrows(IllegalArgumentException.class,
                () -> limited.uploadPart(UPLOAD_ID, 2, new ByteArrayInputStream(new byte[500]), 500L,
                        "application/octet-stream", USER_ID));
        assertTrue(cumulativeExceeded.getMessage().contains("存储空间已达上限"));

        limited.uploadPart(UPLOAD_ID, 2, new ByteArrayInputStream(new byte[400]), 400L,
                "application/octet-stream", USER_ID);

        when(storageProvider.listParts(UPLOAD_ID)).thenReturn(List.of(1, 2));
        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(1100L);
        assertThrows(IllegalArgumentException.class, () -> limited.complete(UPLOAD_ID, USER_ID));
        verify(storageProvider, never()).complete(any(), any(), anyInt());

        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(1000L);
        when(storageProvider.complete(UPLOAD_ID, "materials/1/upload-1", 2)).thenReturn("materials/1/upload-1");
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        when(uploadSessionMapper.updateById(any(UploadSession.class))).thenReturn(1);
        assertEquals("materials/1/upload-1", limited.complete(UPLOAD_ID, USER_ID));
    }

    @Test
    void cleanupExpiredSessionsAbortsMultipartIdempotentlyAndBlocksExpiredUploads() {
        UploadSession expired1 = new UploadSession();
        expired1.setId(11L);
        expired1.setUploadId("expired-1");
        expired1.setStatus("INIT");
        expired1.setCreatedAt(LocalDateTime.now().minusHours(25));

        UploadSession raced = new UploadSession();
        raced.setId(12L);
        raced.setUploadId("raced-2");
        raced.setStatus("INIT");
        raced.setCreatedAt(LocalDateTime.now().minusHours(26));

        when(uploadSessionMapper.selectList(any())).thenReturn(List.of(expired1, raced));
        when(uploadSessionMapper.update(isNull(), any())).thenReturn(1, 0);

        int cleaned = service.cleanupExpiredSessions();
        assertEquals(1, cleaned);
        verify(storageProvider).abortMultipart("expired-1");
        verify(storageProvider, never()).abortMultipart("raced-2");

        session.setStatus("EXPIRED");
        assertThrows(IllegalArgumentException.class,
                () -> service.uploadPart(UPLOAD_ID, 1, new ByteArrayInputStream(new byte[]{1}), 1L,
                        "application/octet-stream", USER_ID));
        assertThrows(IllegalArgumentException.class, () -> service.complete(UPLOAD_ID, USER_ID));
    }

    @Test
    void rejectsDuplicateZipBeforeCreatingMultipartSession() {
        when(uploadSessionMapper.findDuplicateMaterial(USER_ID, "zip-sha256:" + "a".repeat(64), 4096L, MATERIAL_ID))
                .thenReturn(9L);

        DuplicateMaterialException failure = assertThrows(DuplicateMaterialException.class,
                () -> service.createSession(MATERIAL_ID, 2, USER_ID,
                        "zip-sha256:" + "a".repeat(64), 4096L));

        assertEquals(9L, failure.getMaterialId());
        verify(storageProvider, never()).initMultipart(any());
        verify(uploadSessionMapper, never()).insert(any(UploadSession.class));
    }

    @Test
    void persistsFileFingerprintAndSizeWhenCreatingSession() {
        when(storageProvider.initMultipart(null)).thenReturn("upload-new");

        service.createSession(MATERIAL_ID, 2, USER_ID, "  abc123  ", 4096L);

        var captor = ArgumentCaptor.forClass(UploadSession.class);
        verify(uploadSessionMapper).insert(captor.capture());
        UploadSession inserted = captor.getValue();
        assertEquals("abc123", inserted.getFileHash());
        assertEquals(4096L, inserted.getFileSize());
        assertEquals("INIT", inserted.getStatus());
        assertEquals(2, inserted.getTotalParts());

        assertThrows(IllegalArgumentException.class,
                () -> service.createSession(MATERIAL_ID, 2, USER_ID, "h".repeat(129), 1L));
        assertThrows(IllegalArgumentException.class,
                () -> service.createSession(MATERIAL_ID, 2, USER_ID, "abc", -1L));
    }

    @Test
    void presignPartReturnsShortLivedUrlWithoutExclusiveSessionLock() {
        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.of("https://files.example.com/sujistudy/uploads/upload-1/part-1?sig=1"));

        var result = service.presignPart(UPLOAD_ID, 1, "hash-a", 1024L, 100L, USER_ID);

        assertEquals("https://files.example.com/sujistudy/uploads/upload-1/part-1?sig=1", result.url());
        assertEquals(300, result.expiresInSeconds());
        assertEquals(1, result.partNo());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<UploadSession>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(uploadSessionMapper).selectOne(captor.capture());
        assertThat(captor.getValue().getSqlSegment().toUpperCase())
                .doesNotContain("FOR UPDATE")
                .doesNotContain("LOCK IN SHARE MODE");
        verify(uploadSessionMapper, never()).updateById(any(UploadSession.class));
        verify(uploadSessionMapper, never()).updateDoneParts(anyString(), anyInt());
    }

    @Test
    void rejectsResumeAndPresignWhenFingerprintOrSizeMismatches() {
        session.setFileHash("hash-a");
        session.setFileSize(1024L);

        var hashMismatch = assertThrows(UploadFingerprintConflictException.class,
                () -> service.verifyResume(UPLOAD_ID, "hash-b", 1024L, USER_ID));
        assertTrue(hashMismatch.getMessage().contains("指纹"));
        assertThrows(UploadFingerprintConflictException.class,
                () -> service.verifyResume(UPLOAD_ID, "hash-a", 2048L, USER_ID));
        assertThrows(UploadFingerprintConflictException.class,
                () -> service.presignPart(UPLOAD_ID, 1, "hash-b", 1024L, 100L, USER_ID));
        assertThrows(UploadFingerprintConflictException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID));
        verify(storageProvider, never()).presignPartUrl(anyString(), anyInt(), any(Duration.class));

        assertSame(session, service.verifyResume(UPLOAD_ID, "HASH-A", 1024L, USER_ID));
        session.setFileHash(null);
        session.setFileSize(null);
        assertSame(session, service.verifyResume(UPLOAD_ID, "legacy-any", 123L, USER_ID));
    }

    @Test
    void presignReportsUnsupportedWhenStorageDoesNotIssueUrls() {
        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.empty());

        var exception = assertThrows(UploadPresignUnsupportedException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID));

        assertTrue(exception.getMessage().contains("预签名"));
    }

    @Test
    void presignValidatesOwnershipStatePartRangeAndQuota() {
        session.setStatus("DONE");
        assertThrows(IllegalArgumentException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID));
        session.setStatus("EXPIRED");
        assertThrows(IllegalArgumentException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID));
        session.setStatus("INIT");
        assertThrows(IllegalArgumentException.class,
                () -> service.presignPart(UPLOAD_ID, 3, null, null, 100L, USER_ID));
        verify(storageProvider, never()).presignPartUrl(anyString(), anyInt(), any(Duration.class));

        material.setUserId(8L);
        assertThrows(MaterialNotFoundException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID));
        material.setUserId(USER_ID);

        var limited = new UploadService(materialMapper, new MaterialService(materialMapper),
                uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager,
                10, 5, 1000L, 24L, null);
        when(materialMapper.selectList(any())).thenReturn(List.of());
        when(uploadSessionMapper.selectList(any())).thenReturn(List.of());
        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(900L);
        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.of("https://files.example.com/part-1"));

        var quotaExceeded = assertThrows(IllegalArgumentException.class,
                () -> limited.presignPart(UPLOAD_ID, 1, null, null, 200L, USER_ID));
        assertTrue(quotaExceeded.getMessage().contains("存储空间已达上限"));

        assertEquals("https://files.example.com/part-1",
                limited.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID).url());
    }

    @Test
    void blocksPresignWhenDefaultFiveGigabyteQuotaWouldBeExceeded() {
        long fiveGigabytes = 5_368_709_120L;
        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(fiveGigabytes - 100L);

        var exceeded = assertThrows(IllegalArgumentException.class,
                () -> service.presignPart(UPLOAD_ID, 1, null, null, 101L, USER_ID));
        assertTrue(exceeded.getMessage().contains("存储空间已达上限"));
        verify(storageProvider, never()).presignPartUrl(anyString(), anyInt(), any(Duration.class));

        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.of("https://files.example.com/part-1"));
        assertEquals("https://files.example.com/part-1",
                service.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID).url());
    }

    @Test
    void disablesStorageQuotaWhenMaxBytesIsZeroAndExcludesZeroCopyLocalFiles() {
        UserMapper userMapper = mock(UserMapper.class);
        var unlimited = new UploadService(materialMapper, new MaterialService(materialMapper),
                uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager,
                1000, 5, 0L, 24L, userMapper);
        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(9_999_999_999L);
        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.of("https://files.example.com/unlimited"));
        assertEquals("https://files.example.com/unlimited",
                unlimited.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID).url());

        var capped = new UploadService(materialMapper, new MaterialService(materialMapper),
                uploadSessionMapper, storageProvider, preprocessProducer, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, videoSummaryMapper, transactionManager,
                1000, 5, 1000L, 24L, userMapper);
        Material localVideo = new Material();
        localVideo.setId(88L);
        localVideo.setUserId(USER_ID);
        localVideo.setObjectKey("materials/88/local-video.mp4");
        localVideo.setLocalSourcePath("C:\\Videos\\huge.mp4");
        when(materialMapper.selectList(any())).thenReturn(List.of(localVideo));
        when(storageProvider.objectSize("materials/88/local-video.mp4")).thenReturn(99_999_999L);
        when(storageProvider.uploadedPartsSize(UPLOAD_ID)).thenReturn(0L);
        when(storageProvider.presignPartUrl(UPLOAD_ID, 1, Duration.ofSeconds(300)))
                .thenReturn(Optional.of("https://files.example.com/capped"));
        assertEquals("https://files.example.com/capped",
                capped.presignPart(UPLOAD_ID, 1, null, null, 100L, USER_ID).url());
    }

    @Test
    void presignBatchValidatesAllPartNumbersAndReturnsDistinctPartsInOrder() {
        when(storageProvider.presignPartUrl(eq(UPLOAD_ID), anyInt(), eq(Duration.ofSeconds(300))))
                .thenAnswer(call -> Optional.of("https://files.example.com/part-" + call.getArgument(1)));

        var result = service.presignParts(UPLOAD_ID, List.of(2, 1, 2), null, null, 100L, USER_ID);

        assertEquals(300, result.expiresInSeconds());
        assertEquals(List.of(1, 2), result.parts().stream().map(UploadService.PresignedPart::partNo).toList());
        assertThrows(IllegalArgumentException.class,
                () -> service.presignParts(UPLOAD_ID, List.of(1, 3), null, null, 100L, USER_ID));
        assertThrows(IllegalArgumentException.class,
                () -> service.presignParts(UPLOAD_ID, List.of(), null, null, 100L, USER_ID));
    }

    private List<LambdaUpdateWrapper<Material>> captureMaterialUpdates(int count) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<Material>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(materialMapper, times(count)).update(isNull(), captor.capture());
        return captor.getAllValues().stream().map(wrapper -> (LambdaUpdateWrapper<Material>) wrapper).toList();
    }

    private static boolean scopedToMaterial(Wrapper<?> wrapper) {
        return wrapper instanceof LambdaQueryWrapper<?> query
                && query.getSqlSegment().contains("material_id =")
                && query.getParamNameValuePairs().containsValue(MATERIAL_ID);
    }
}
