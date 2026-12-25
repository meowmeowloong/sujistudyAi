package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PdfPageRenderServiceTest {

    private static final long MATERIAL_ID = 7L;

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final PdfPageRenderService service = new PdfPageRenderService(
            materialMapper, materialBlockMapper, storageProvider, inlineExecutor());
    private final Material material = new Material();

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), Material.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test-block"),
                MaterialBlock.class);
        material.setId(MATERIAL_ID);
        material.setUserId(1L);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setObjectKey("materials/7/object");
        material.setTitle("网络讲义.pdf");
        material.setPageCount(3);
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
    }

    @Test
    void skipsRenderWhenEveryPageAlreadyHasImageBlock() {
        when(materialBlockMapper.selectCount(any())).thenReturn(3L);

        assertFalse(service.needsPageRender(MATERIAL_ID));
    }

    @Test
    void needsRenderWhenRenderedPagesAreFewerThanPageCount() {
        when(materialBlockMapper.selectCount(any())).thenReturn(1L);

        assertTrue(service.needsPageRender(MATERIAL_ID));
    }

    @Test
    void skipsNonPdfAndUnknownPageCountMaterials() {
        when(materialBlockMapper.selectCount(any())).thenReturn(0L);
        material.setTitle("课堂笔记.md");
        material.setObjectKey("materials/7/object.md");

        assertFalse(service.needsPageRender(MATERIAL_ID));

        material.setTitle("网络讲义.pdf");
        material.setObjectKey("materials/7/object.pdf");
        material.setPageCount(null);
        assertFalse(service.needsPageRender(MATERIAL_ID));
    }

    @Test
    void asyncRenderDoesNothingWhenPagesAreAlreadyRendered() {
        when(materialBlockMapper.selectCount(any())).thenReturn(3L);

        service.renderPagesAsync(MATERIAL_ID);

        verify(storageProvider, never()).getObject(anyString());
        verify(materialBlockMapper, never()).insert(any(MaterialBlock.class));
    }

    @Test
    void asyncRenderSwallowsFailureAndKeepsMaterialUntouched() {
        when(materialBlockMapper.selectCount(any())).thenReturn(0L);
        when(storageProvider.getObject(anyString())).thenThrow(new IllegalStateException("对象不存在"));

        service.renderPagesAsync(MATERIAL_ID);

        verify(materialBlockMapper, never()).insert(any(MaterialBlock.class));
        verify(materialMapper, never()).updateById(any(Material.class));
    }

    @Test
    void asyncRenderIgnoresInvalidMaterialId() {
        service.renderPagesAsync(0L);
        service.renderPagesAsync(null);

        verify(materialMapper, never()).selectById(anyLong());
    }

    @Test
    void detectsPdfByHeaderWhenExtensionIsNotPdf() throws IOException {
        material.setTitle("课件");
        material.setObjectKey("materials/7/upload");
        when(materialBlockMapper.selectCount(any())).thenReturn(0L);
        when(storageProvider.getObject("materials/7/upload", 0L, 4L))
                .thenReturn(new ByteArrayInputStream("%PDF".getBytes()));

        assertTrue(service.needsPageRender(MATERIAL_ID));
    }

    @Test
    void skipsOfficeAndMarkdownMaterialsWithoutProbingObject() {
        when(materialBlockMapper.selectCount(any())).thenReturn(0L);
        material.setTitle("课件");
        material.setObjectKey("materials/7/upload.pptx");

        assertFalse(service.needsPageRender(MATERIAL_ID));

        material.setObjectKey("materials/7/content.md");
        assertFalse(service.needsPageRender(MATERIAL_ID));
        verify(storageProvider, never()).getObject(anyString(), anyLong(), anyLong());
    }

    @Test
    void asyncRenderReadsPdfWhenPagesAreMissing() throws IOException {
        when(materialBlockMapper.selectCount(any())).thenReturn(0L);
        when(storageProvider.getObject("materials/7/object"))
                .thenReturn(new ByteArrayInputStream("%PDF-1.4".getBytes()));

        service.renderPagesAsync(MATERIAL_ID);

        // 损坏的 PDF 在渲染阶段失败，日志记录后不向外抛。
        verify(storageProvider).getObject("materials/7/object");
        verify(materialBlockMapper, never()).insert(any(MaterialBlock.class));
    }

    @Test
    void preservesExistingImageBlockAndOnlyRendersMissingPages() throws IOException {
        byte[] pdf = blankPdf(2);
        when(storageProvider.getObject("materials/7/object"))
                .thenAnswer(invocation -> new ByteArrayInputStream(pdf));
        MaterialBlock existing = new MaterialBlock();
        existing.setId(10L);
        existing.setMaterialId(MATERIAL_ID);
        existing.setBlockType("IMAGE");
        existing.setPageNo(1);
        existing.setBlockIndex(0);
        existing.setText("""
                {"pageNo":1,"objectKey":"materials/7/pages/page-1.png","width":1,"height":1,"sizeBytes":10}
                """);
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(existing));
        when(storageProvider.objectSize("materials/7/pages/page-1.png")).thenReturn(10L);

        PdfPageRenderService.PageRenderResult result = service.renderPages(MATERIAL_ID);

        Assertions.assertEquals(2, result.pageCount());
        verify(materialBlockMapper, never()).delete(any());
        verify(materialBlockMapper, never()).updateById(any(MaterialBlock.class));
        verify(storageProvider, never()).putObject(eq("materials/7/pages/page-1.png"),
                any(), anyLong(), anyString());
        verify(storageProvider).putObject(eq("materials/7/pages/page-2.png"),
                any(), anyLong(), eq("image/png"));
        ArgumentCaptor<MaterialBlock> inserted = ArgumentCaptor.forClass(MaterialBlock.class);
        verify(materialBlockMapper).insert(inserted.capture());
        org.assertj.core.api.Assertions.assertThat(inserted.getValue().getPageNo()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(inserted.getValue().getBlockIndex()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(inserted.getValue().getText())
                .contains("materials/7/pages/page-2.png");
    }

    @Test
    void updatesExistingImageBlockInPlaceWhenObjectIsMissing() throws IOException {
        byte[] pdf = blankPdf(1);
        when(storageProvider.getObject("materials/7/object"))
                .thenAnswer(invocation -> new ByteArrayInputStream(pdf));
        MaterialBlock existing = new MaterialBlock();
        existing.setId(11L);
        existing.setMaterialId(MATERIAL_ID);
        existing.setBlockType("IMAGE");
        existing.setPageNo(1);
        existing.setBlockIndex(4);
        existing.setText("{\"pageNo\":1,\"objectKey\":\"materials/7/pages/page-1.png\"}");
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(existing));
        when(storageProvider.objectSize("materials/7/pages/page-1.png")).thenThrow(new IllegalStateException("缺失"));

        service.renderPages(MATERIAL_ID);

        verify(materialBlockMapper, never()).delete(any());
        verify(materialBlockMapper, never()).insert(any(MaterialBlock.class));
        verify(materialBlockMapper).updateById(existing);
        org.assertj.core.api.Assertions.assertThat(existing.getBlockIndex()).isEqualTo(4);
        org.assertj.core.api.Assertions.assertThat(existing.getText()).contains("materials/7/pages/page-1.png");
    }

    private static byte[] blankPdf(int pageCount) throws IOException {
        try (PDDocument document = new PDDocument()) {
            for (int index = 0; index < pageCount; index++) {
                document.addPage(new PDPage());
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    private static ExecutorService inlineExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }
}
