package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.entity.VideoSummary;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.rag.QdrantClient;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MaterialServiceTest {
    private static final long MATERIAL_ID = 4L;
    private static final long USER_ID = 7L;
    private static final String OBJECT_KEY = "materials/import/test.mp4";
    private static final String MATERIAL_PREFIX = "materials/4/";

    private final MaterialMapper mapper = mock(MaterialMapper.class);
    private final MaterialService service = new MaterialService(mapper);
    private final MaterialBlockMapper blocks = mock(MaterialBlockMapper.class);
    private final QuestionMapper questions = mock(QuestionMapper.class);
    private final VideoSegmentMapper segments = mock(VideoSegmentMapper.class);
    private final VideoFrameMapper frames = mock(VideoFrameMapper.class);
    private final UploadSessionMapper uploads = mock(UploadSessionMapper.class);
    private final VideoSummaryMapper summaries = mock(VideoSummaryMapper.class);
    private final StorageProvider storage = mock(StorageProvider.class);
    private final QdrantClient qdrant = mock(QdrantClient.class);
    private final ExecutorService cleanupExecutor = mock(ExecutorService.class);
    private final MaterialService deletionService = new MaterialService(mapper, blocks, questions, segments, frames,
            uploads, summaries, storage, qdrant, cleanupExecutor);

    @BeforeAll
    static void initializeTableMetadata() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        for (Class<?> entity : List.of(Material.class, MaterialBlock.class, Question.class, VideoSegment.class,
                VideoFrame.class, UploadSession.class, VideoSummary.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @AfterEach
    void clearTransaction() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void createsMaterialWithOwner() {
        Material stored = new Material();
        stored.setId(4L);
        stored.setUserId(7L);
        when(mapper.insert(any(Material.class))).thenAnswer(call -> {
            Material material = call.getArgument(0);
            assertEquals(7L, material.getUserId());
            material.setId(4L);
            return 1;
        });
        when(mapper.selectById(4L)).thenReturn(stored);

        assertSame(stored, service.create("LECTURE_PDF", "Chapter 1", 7L));
    }

    @Test
    void listsMaterialsWithOwnerPredicate() {
        Material owned = new Material();
        owned.setUserId(7L);
        when(mapper.selectList(any())).thenAnswer(call -> {
            QueryWrapper<?> query = call.getArgument(0);
            assertEquals("(user_id = #{ew.paramNameValuePairs.MPGENVAL1})", query.getSqlSegment());
            assertEquals(7L, query.getParamNameValuePairs().get("MPGENVAL1"));
            return List.of(owned);
        });

        assertEquals(List.of(owned), service.list(7L));
    }

    @Test
    void cannotFindAnotherUsersMaterial() {
        Material foreign = new Material();
        foreign.setUserId(8L);
        when(mapper.selectById(4L)).thenReturn(foreign);

        assertTrue(service.findById(4L, 7L).isEmpty());
        assertSame(foreign, service.findById(4L, 8L).orElseThrow());
    }

    @Test
    void deletesOwnedMaterialAndQueuesCleanupAfterCommit() {
        stubOwnedMaterial("materials/4/previous-upload", OBJECT_KEY);
        when(uploads.selectList(any())).thenReturn(List.of(upload("first"), upload("second")));
        beginTransaction();

        deletionService.delete(MATERIAL_ID, USER_ID);

        var order = inOrder(mapper, blocks, questions, segments, frames, uploads, summaries);
        order.verify(mapper).selectById(MATERIAL_ID);
        order.verify(uploads).selectList(argThat(wrapper -> scopedToMaterial(wrapper)
                && wrapper.getSqlSegment().endsWith("FOR UPDATE")));
        order.verify(mapper).selectOne(argThat(wrapper -> wrapper instanceof LambdaQueryWrapper<?> query
                && query.getSqlSegment().contains("id =")
                && query.getSqlSegment().contains("user_id =")
                && query.getSqlSegment().endsWith("FOR UPDATE")
                && query.getParamNameValuePairs().values().containsAll(List.of(MATERIAL_ID, USER_ID))));
        order.verify(blocks).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(questions).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(segments).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(frames).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(uploads).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(summaries).delete(argThat(MaterialServiceTest::scopedToMaterial));
        order.verify(mapper).deleteById(MATERIAL_ID);
        verifyNoInteractions(cleanupExecutor, storage, qdrant);

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        var cleanup = ArgumentCaptor.forClass(Runnable.class);
        verify(cleanupExecutor).execute(cleanup.capture());
        verifyNoInteractions(storage, qdrant);
        cleanup.getValue().run();
        verify(storage).deleteObject(OBJECT_KEY);
        verify(storage).deleteByPrefix(MATERIAL_PREFIX);
        verify(storage).deleteByPrefix("uploads/first/");
        verify(storage).deleteByPrefix("uploads/second/");
        verifyNoMoreInteractions(storage);
        verify(qdrant).deleteByMaterial(MATERIAL_ID);
    }

    @Test
    void rejectsMissingAndForeignMaterialBeforeDeletingAnything() {
        Material foreign = material(null);
        foreign.setUserId(8L);
        when(mapper.selectById(MATERIAL_ID)).thenReturn(foreign);

        assertThrows(MaterialNotFoundException.class, () -> deletionService.delete(99L, USER_ID));
        assertThrows(MaterialNotFoundException.class, () -> deletionService.delete(MATERIAL_ID, USER_ID));

        verify(mapper, never()).deleteById(anyLong());
        verifyNoInteractions(blocks, questions, segments, frames, uploads, summaries, cleanupExecutor, storage, qdrant);
    }

    @Test
    void skipsExternalCleanupAfterRollback() {
        stubOwnedMaterial(OBJECT_KEY, OBJECT_KEY);
        beginTransaction();

        deletionService.delete(MATERIAL_ID, USER_ID);
        TransactionSynchronizationManager.getSynchronizations().forEach(synchronization ->
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verifyNoInteractions(cleanupExecutor, storage, qdrant);
    }

    @Test
    void skipsExternalCleanupWhenTransactionSynchronizationIsUnavailable() {
        stubOwnedMaterial(OBJECT_KEY, OBJECT_KEY);
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertDoesNotThrow(() -> deletionService.delete(MATERIAL_ID, USER_ID));

        verify(mapper).deleteById(MATERIAL_ID);
        verifyNoInteractions(cleanupExecutor, storage, qdrant);
    }

    @Test
    void skipsExternalCleanupWhenExternalExecutorRejectsTheTask() {
        stubOwnedMaterial(OBJECT_KEY, OBJECT_KEY);
        doThrow(new RejectedExecutionException("queue full")).when(cleanupExecutor).execute(any());
        beginTransaction();

        deletionService.delete(MATERIAL_ID, USER_ID);
        assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit));

        verify(mapper).deleteById(MATERIAL_ID);
        verify(cleanupExecutor).execute(any());
        verifyNoInteractions(storage, qdrant);
    }

    @Test
    void cleansUpImmediatelyWithoutTransactionEvenAfterExternalCleanupFailures() {
        stubOwnedMaterial(OBJECT_KEY, OBJECT_KEY);
        when(uploads.selectList(any())).thenReturn(List.of(upload("first"), upload("second")));
        doThrow(new IllegalStateException("object delete failed")).when(storage).deleteObject(OBJECT_KEY);
        doThrow(new IllegalStateException("prefix delete failed")).when(storage).deleteByPrefix("uploads/first/");
        doThrow(new IllegalStateException("Qdrant unavailable")).when(qdrant).deleteByMaterial(MATERIAL_ID);

        assertDoesNotThrow(() -> deletionService.delete(MATERIAL_ID, USER_ID));

        var order = inOrder(mapper, storage, qdrant);
        order.verify(mapper).deleteById(MATERIAL_ID);
        order.verify(storage).deleteObject(OBJECT_KEY);
        order.verify(storage).deleteByPrefix(MATERIAL_PREFIX);
        order.verify(storage).deleteByPrefix("uploads/first/");
        order.verify(storage).deleteByPrefix("uploads/second/");
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        verifyNoInteractions(cleanupExecutor);
    }

    @Test
    void deletesMaterialWithNoObjectOrExternalClients() {
        stubOwnedMaterial(null, null);
        var serviceWithoutClients = new MaterialService(mapper, blocks, questions, segments, frames,
                uploads, summaries, null, null);

        serviceWithoutClients.delete(MATERIAL_ID, USER_ID);

        verify(mapper).deleteById(MATERIAL_ID);
    }

    private void stubOwnedMaterial(String originalKey, String currentKey) {
        when(mapper.selectById(MATERIAL_ID)).thenReturn(material(originalKey));
        when(mapper.selectOne(any())).thenReturn(material(currentKey));
        when(mapper.deleteById(MATERIAL_ID)).thenReturn(1);
    }

    private static Material material(String objectKey) {
        var material = new Material();
        material.setId(MATERIAL_ID);
        material.setUserId(USER_ID);
        material.setObjectKey(objectKey);
        return material;
    }

    private static UploadSession upload(String uploadId) {
        var session = new UploadSession();
        session.setUploadId(uploadId);
        return session;
    }

    private static boolean scopedToMaterial(Wrapper<?> wrapper) {
        return wrapper instanceof LambdaQueryWrapper<?> query
                && query.getSqlSegment().startsWith("(material_id = ")
                && query.getParamNameValuePairs().containsValue(MATERIAL_ID);
    }

    private static void beginTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }
}
