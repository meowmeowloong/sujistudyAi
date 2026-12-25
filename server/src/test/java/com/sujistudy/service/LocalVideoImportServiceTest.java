package com.sujistudy.service;

import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.LocalStorageProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalVideoImportServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void importMarksMaterialProcessingBeforeEnqueueing() throws IOException {
        Path video = tempDir.resolve("lecture.mp4");
        Files.write(video, new byte[]{1, 2, 3});
        MaterialService materialService = mock(MaterialService.class);
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        LocalStorageProvider storageProvider = mock(LocalStorageProvider.class);
        TaskQueueGateway taskQueueGateway = mock(TaskQueueGateway.class);
        Material created = new Material();
        created.setId(9L);
        created.setMaterialType(MaterialType.VIDEO);
        created.setStatus("CREATED");
        when(materialService.create("VIDEO", "第一讲", 1L)).thenReturn(created);
        when(materialMapper.updateById(any(Material.class))).thenReturn(1);
        var service = new LocalVideoImportService(materialService, materialMapper, storageProvider, taskQueueGateway);

        Material material = service.importLocalVideo(video.toString(), "第一讲", 1L);

        ArgumentCaptor<Material> captor = ArgumentCaptor.forClass(Material.class);
        verify(materialMapper).updateById(captor.capture());
        Material updated = captor.getValue();
        assertEquals("PROCESSING", updated.getStatus());
        assertNull(updated.getPreprocessStage());
        assertEquals(0, updated.getPreprocessAttempt());
        assertEquals(video.toAbsolutePath().normalize().toString(), updated.getLocalSourcePath());
        assertEquals("PROCESSING", material.getStatus());
        assertTrue(updated.getObjectKey().startsWith("materials/9/local-"));
        verify(storageProvider).registerLocalFile(eq(updated.getObjectKey()), eq(video.toAbsolutePath().normalize()));
        verify(taskQueueGateway).enqueuePreprocess(9L);
    }

    @Test
    void importMarksFailedWhenEnqueueFails() throws IOException {
        Path video = tempDir.resolve("lecture.mp4");
        Files.write(video, new byte[]{1, 2, 3});
        MaterialService materialService = mock(MaterialService.class);
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        LocalStorageProvider storageProvider = mock(LocalStorageProvider.class);
        TaskQueueGateway taskQueueGateway = mock(TaskQueueGateway.class);
        Material created = new Material();
        created.setId(9L);
        created.setMaterialType(MaterialType.VIDEO);
        created.setStatus("CREATED");
        when(materialService.create("VIDEO", "第一讲", 1L)).thenReturn(created);
        when(materialMapper.updateById(any(Material.class))).thenReturn(1);
        doThrow(new RuntimeException("queue full")).when(taskQueueGateway).enqueuePreprocess(9L);
        var service = new LocalVideoImportService(materialService, materialMapper, storageProvider, taskQueueGateway);

        Material material = service.importLocalVideo(video.toString(), "第一讲", 1L);

        assertEquals("FAILED", material.getStatus());
        assertEquals("预处理入队失败，请重试", material.getPreprocessError());
    }

    @Test
    void importLocalFileSupportsDocumentsAndRejectsZip() throws IOException {
        Path docx = tempDir.resolve("exam.docx");
        Files.write(docx, new byte[]{1, 2, 3, 4});
        MaterialService materialService = mock(MaterialService.class);
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        LocalStorageProvider storageProvider = mock(LocalStorageProvider.class);
        TaskQueueGateway taskQueueGateway = mock(TaskQueueGateway.class);
        Material created = new Material();
        created.setId(15L);
        created.setMaterialType(MaterialType.PAST_EXAM);
        created.setStatus("CREATED");
        when(materialService.create("PAST_EXAM", "exam.docx", 1L)).thenReturn(created);
        when(materialMapper.updateById(any(Material.class))).thenReturn(1);
        var service = new LocalVideoImportService(materialService, materialMapper, storageProvider, taskQueueGateway);

        Material material = service.importLocalFile(docx.toString(), "PAST_EXAM", "", 1L);

        assertEquals("PROCESSING", material.getStatus());
        assertEquals(docx.toAbsolutePath().normalize().toString(), material.getLocalSourcePath());
        verify(storageProvider).registerLocalFile(eq(material.getObjectKey()), eq(docx.toAbsolutePath().normalize()));
        verify(taskQueueGateway).enqueuePreprocess(15L);

        Path zip = tempDir.resolve("notes.zip");
        Files.write(zip, new byte[]{1, 2});
        Material zipCreated = new Material();
        zipCreated.setId(16L);
        zipCreated.setMaterialType(MaterialType.PAST_EXAM);
        zipCreated.setStatus("CREATED");
        when(materialService.create("PAST_EXAM", "notes.zip", 1L)).thenReturn(zipCreated);
        Material zipMaterial = service.importLocalFile(zip.toString(), "PAST_EXAM", "", 1L);
        assertEquals("PROCESSING", zipMaterial.getStatus());
        verify(taskQueueGateway).enqueuePreprocess(16L);

        Path exe = tempDir.resolve("bad.exe");
        Files.write(exe, new byte[]{1, 2});
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.importLocalFile(exe.toString(), "PAST_EXAM", "", 1L));
    }
}
