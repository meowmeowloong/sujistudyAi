package com.sujistudy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sujistudy.asr.AsrProvider;
import com.sujistudy.asr.AsrSegment;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class VideoTranscriptionServiceTest {
    @Mock private MaterialMapper materialMapper;
    @Mock private VideoSegmentMapper segmentMapper;
    @Mock private AsrProvider asrProvider;
    @Mock private StorageProvider storageProvider;
    @InjectMocks private VideoTranscriptionService service;

    @Test
    void replacesSegmentsAndUpdatesDuration() {
        Material material = material(MaterialType.VIDEO);
        var stream = new ByteArrayInputStream(new byte[]{1});
        when(materialMapper.selectById(7L)).thenReturn(material);
        when(storageProvider.getObject("video")).thenReturn(stream);
        when(asrProvider.transcribe(stream))
                .thenReturn(List.of(new AsrSegment(100, 1250, "first", "1"),
                        new AsrSegment(1400, 2501, "second", null)));

        var result = service.transcribe(7L);

        var order = inOrder(segmentMapper, materialMapper);
        var inserted = ArgumentCaptor.forClass(VideoSegment.class);
        var updated = ArgumentCaptor.forClass(Material.class);
        order.verify(segmentMapper).delete(isA(LambdaQueryWrapper.class));
        order.verify(segmentMapper, times(2)).insert(inserted.capture());
        order.verify(materialMapper).updateById(updated.capture());
        assertEquals(List.of("first", "second"), inserted.getAllValues().stream().map(VideoSegment::getText).toList());
        assertEquals("1", inserted.getAllValues().get(0).getSpeaker());
        assertNull(inserted.getValue().getSpeaker());
        assertEquals(7L, inserted.getValue().getMaterialId());
        assertEquals(1400L, inserted.getValue().getStartMs());
        assertEquals(2501L, inserted.getValue().getEndMs());
        assertEquals(3, updated.getValue().getDurationSec());
        assertEquals(7L, result.materialId());
        assertEquals(2, result.segmentCount());
        assertEquals(3, result.durationSec());
    }

    @Test
    void runsAsrOutsideTransactionAndPersistsSegmentsInShortTransaction() {
        Material material = material(MaterialType.VIDEO);
        var stream = new ByteArrayInputStream(new byte[]{1});
        when(materialMapper.selectById(7L)).thenReturn(material);
        when(storageProvider.getObject("video")).thenReturn(stream);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        TransactionStatus transactionStatus = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenReturn(transactionStatus);
        service.setTransactionManager(transactionManager);
        when(asrProvider.transcribe(stream)).thenAnswer(invocation -> {
            verify(transactionManager, never()).getTransaction(any(TransactionDefinition.class));
            return List.of(new AsrSegment(0, 1500, "第一句", null));
        });

        var result = service.transcribe(7L);

        assertEquals(2, result.durationSec());
        InOrder order = inOrder(transactionManager, segmentMapper);
        order.verify(transactionManager).getTransaction(any(TransactionDefinition.class));
        order.verify(segmentMapper).delete(isA(LambdaQueryWrapper.class));
        order.verify(segmentMapper).insert(isA(VideoSegment.class));
        order.verify(transactionManager).commit(transactionStatus);
    }

    @Test
    void skipsPersistenceWhenMaterialDeletedDuringAsr() {
        Material material = material(MaterialType.VIDEO);
        var stream = new ByteArrayInputStream(new byte[]{1});
        when(materialMapper.selectById(7L)).thenReturn(material, (Material) null);
        when(storageProvider.getObject("video")).thenReturn(stream);
        when(asrProvider.transcribe(stream)).thenReturn(List.of(new AsrSegment(0, 1500, "第一句", null)));

        var result = service.transcribe(7L);

        assertNull(result.durationSec());
        verifyNoInteractions(segmentMapper);
    }

    @Test
    void rejectsNonVideoMaterial() {
        when(materialMapper.selectById(7L)).thenReturn(material(MaterialType.LECTURE_PDF));

        assertEquals("只有视频材料可以转写",
                assertThrows(IllegalArgumentException.class, () -> service.transcribe(7L)).getMessage());
        verifyNoInteractions(segmentMapper, asrProvider, storageProvider);
    }

    @Test
    void hasSegmentsDelegatesToMapperExists() {
        when(segmentMapper.exists(isA(LambdaQueryWrapper.class))).thenReturn(true);

        assertTrue(service.hasSegments(7L));
    }

    @Test
    void saveImportedSegmentsLocksMaterialReplacesSegmentsAndUpdatesDuration() {
        Material material = material(MaterialType.VIDEO);
        when(materialMapper.selectOne(isA(LambdaQueryWrapper.class))).thenReturn(material);

        service.saveImportedSegments(7L, List.of(
                new AsrSegment(0, 1500, "第一句", null),
                new AsrSegment(1600, 4200, "第二句", null)));

        var inserted = ArgumentCaptor.forClass(VideoSegment.class);
        var updated = ArgumentCaptor.forClass(Material.class);
        verify(segmentMapper).delete(isA(LambdaQueryWrapper.class));
        verify(segmentMapper, times(2)).insert(inserted.capture());
        verify(materialMapper).updateById(updated.capture());
        assertEquals(List.of("第一句", "第二句"), inserted.getAllValues().stream().map(VideoSegment::getText).toList());
        assertEquals(5, updated.getValue().getDurationSec());
    }

    @Test
    void saveImportedSegmentsIgnoresEmptyInput() {
        service.saveImportedSegments(7L, List.of());
        service.saveImportedSegments(7L, null);
        verifyNoInteractions(materialMapper, segmentMapper);
    }

    private Material material(MaterialType type) {
        Material material = new Material();
        material.setId(7L);
        material.setMaterialType(type);
        material.setObjectKey("video");
        return material;
    }
}
