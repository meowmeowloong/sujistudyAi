package com.sujistudy.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.extract.DocumentExtractor;
import com.sujistudy.extract.DocxDocumentExtractor;
import com.sujistudy.extract.ExtractedBlock;
import com.sujistudy.extract.MineruDocumentExtractor;
import com.sujistudy.extract.PdfDocumentExtractor;
import com.sujistudy.extract.PptxDocumentExtractor;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExtractionServiceTest {

    private static final long MATERIAL_ID = 3L;
    private static final String OBJECT_KEY = "materials/3/object";
    private static final byte[] PDF_BYTES = {'%', 'P', 'D', 'F', '-', '1', '.', '7'};

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final PdfDocumentExtractor pdfExtractor = mock(PdfDocumentExtractor.class);
    private final PptxDocumentExtractor pptxExtractor = mock(PptxDocumentExtractor.class);
    private final DocxDocumentExtractor docxExtractor = mock(DocxDocumentExtractor.class);
    private final MineruDocumentExtractor mineruExtractor = mock(MineruDocumentExtractor.class);
    private final ImageTextRecognizer imageTextRecognizer = mock(ImageTextRecognizer.class);
    private final Material material = new Material();

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);

        material.setId(MATERIAL_ID);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setObjectKey(OBJECT_KEY);
        when(materialMapper.selectOne(any())).thenReturn(material);
        when(storageProvider.getObject(OBJECT_KEY)).thenAnswer(invocation ->
                new ByteArrayInputStream(PDF_BYTES));
    }

    @Test
    void usesMineruWhenEnabled() {
        ExtractedBlock block = new ExtractedBlock("PARAGRAPH", 1, null, 0, "来自 MinerU");
        when(mineruExtractor.extractWithPageCount(any()))
                .thenReturn(new DocumentExtractor.Extraction(List.of(block), 1));

        ExtractionService.ExtractionResult result = service("mineru").extract(MATERIAL_ID);

        assertThat(result.blockCount()).isEqualTo(1);
        assertThat(result.pageCount()).isEqualTo(1);
        verify(pdfExtractor, never()).extractWithPageCount(any());
        verify(materialBlockMapper).insert(anyList());
    }

    @Test
    void fallsBackToPdfboxAndLogsWhenMineruFails() {
        ExtractedBlock block = new ExtractedBlock("PARAGRAPH", 1, null, 0, "来自 PDFBox");
        when(mineruExtractor.extractWithPageCount(any()))
                .thenThrow(new IllegalStateException("sidecar unavailable"));
        when(pdfExtractor.extractWithPageCount(any()))
                .thenReturn(new DocumentExtractor.Extraction(List.of(block), 1));

        Logger logger = (Logger) LoggerFactory.getLogger(ExtractionService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ExtractionService.ExtractionResult result = service("mineru").extract(MATERIAL_ID);

            assertThat(result.blockCount()).isEqualTo(1);
            assertThat(appender.list)
                    .anySatisfy(event -> assertThat(event.getFormattedMessage())
                            .contains("DOC parser fallback to pdfbox"));
        } finally {
            logger.detachAppender(appender);
        }
        verify(pdfExtractor).extractWithPageCount(any());
    }

    @Test
    void skipsMineruWhenParserIsSetToPdfbox() {
        ExtractedBlock block = new ExtractedBlock("PARAGRAPH", 1, null, 0, "来自 PDFBox");
        when(pdfExtractor.extractWithPageCount(any()))
                .thenReturn(new DocumentExtractor.Extraction(List.of(block), 1));

        ExtractionService.ExtractionResult result = service("pdfbox").extract(MATERIAL_ID);

        assertThat(result.blockCount()).isEqualTo(1);
        verifyNoInteractions(mineruExtractor);
    }

    @Test
    void extractsMarkdownHeadingsAndParagraphsAndPreservesArchiveImageBlocks() {
        String cleanedKey = OBJECT_KEY + "/content.md";
        material.setObjectKey(cleanedKey);
        String markdown = "\uFEFF# 课程讲义\r\n第一行\r\n第二行\r\n\r\n## 小节\r\n最后一段";
        when(storageProvider.getObject(cleanedKey)).thenReturn(
                new ByteArrayInputStream(markdown.getBytes(StandardCharsets.UTF_8)));

        ExtractionService.ExtractionResult result = service("mineru").extract(MATERIAL_ID);

        assertThat(result).isEqualTo(new ExtractionService.ExtractionResult(MATERIAL_ID, 4, 1));
        assertThat(insertedBlocks()).extracting(MaterialBlock::getBlockType, MaterialBlock::getText,
                        MaterialBlock::getPageNo, MaterialBlock::getBlockIndex)
                .containsExactly(tuple("TITLE", "课程讲义", 1, 0), tuple("PARAGRAPH", "第一行\n第二行", 1, 1),
                        tuple("TITLE", "小节", 1, 2), tuple("PARAGRAPH", "最后一段", 1, 3));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<MaterialBlock>> delete = ArgumentCaptor.forClass(Wrapper.class);
        verify(materialBlockMapper).delete(delete.capture());
        assertThat(delete.getValue().getSqlSegment()).contains("block_type <>");
        verifyNoInteractions(mineruExtractor, pdfExtractor, pptxExtractor, docxExtractor);
    }

    @Test
    void extractsUtf8PlainTextSlidesOnOnePage() {
        material.setMaterialType(MaterialType.SLIDE);
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(
                new ByteArrayInputStream("第一段\n\n第二段".getBytes(StandardCharsets.UTF_8)));

        assertThat(service("mineru").extract(MATERIAL_ID)).isEqualTo(
                new ExtractionService.ExtractionResult(MATERIAL_ID, 2, 1));
        assertThat(insertedBlocks()).extracting(MaterialBlock::getBlockType, MaterialBlock::getText)
                .containsExactly(tuple("PARAGRAPH", "第一段"), tuple("PARAGRAPH", "第二段"));
        verifyNoInteractions(mineruExtractor, pdfExtractor, pptxExtractor, docxExtractor);
    }

    @Test
    void rejectsBinaryBytesInsteadOfSavingThemAsText() {
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(new byte[]{'a', 0, 'b'}));

        assertThatThrownBy(() -> service("mineru").extract(MATERIAL_ID)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(materialBlockMapper, mineruExtractor, pdfExtractor, pptxExtractor, docxExtractor);
    }

    @Test
    void recognizesSingleJpegImageAsOnePageQuestion() {
        byte[] jpeg = jpegBytes();
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(jpeg));
        when(imageTextRecognizer.recognize(any(byte[].class), any()))
                .thenReturn(java.util.Optional.of("1. 以下哪个协议提供可靠传输？\nA. TCP\nB. UDP"));

        ExtractionService.ExtractionResult result = service("mineru").extract(MATERIAL_ID);

        assertThat(result).isEqualTo(new ExtractionService.ExtractionResult(MATERIAL_ID, 2, 1));
        verify(imageTextRecognizer).recognize(any(byte[].class), org.mockito.ArgumentMatchers.eq("image/jpeg"));
        verifyNoInteractions(mineruExtractor, pdfExtractor, pptxExtractor, docxExtractor);
        assertThat(insertedBlocks()).extracting(MaterialBlock::getBlockType, MaterialBlock::getPageNo)
                .containsExactly(tuple("PARAGRAPH", 1), tuple("IMAGE", 1));
        assertThat(insertedBlocks().get(0).getText()).contains("可靠传输");
        assertThat(insertedBlocks().get(1).getText()).contains("\"objectKey\"").contains(OBJECT_KEY);
    }

    @Test
    void failsClearlyWhenImageHasNoRecognizableText() {
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(jpegBytes()));
        when(imageTextRecognizer.recognize(any(byte[].class), any())).thenReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> service("mineru").extract(MATERIAL_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("图片中未识别到可读文字");
        verifyNoInteractions(materialBlockMapper, mineruExtractor, pdfExtractor);
    }

    @Test
    void rejectsImageWhenVisionModelCallFails() {
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(jpegBytes()));
        when(imageTextRecognizer.recognize(any(byte[].class), any()))
                .thenThrow(new IllegalStateException("调用 Magpie 图片题干转写失败"));

        assertThatThrownBy(() -> service("mineru").extract(MATERIAL_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("图片题干识别失败");
        verifyNoInteractions(materialBlockMapper);
    }

    private List<MaterialBlock> insertedBlocks() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MaterialBlock>> blocks = ArgumentCaptor.forClass(List.class);
        verify(materialBlockMapper).insert(blocks.capture());
        return blocks.getValue();
    }

    private ExtractionService service(String parser) {
        return new ExtractionService(materialMapper, materialBlockMapper, storageProvider,
                pdfExtractor, pptxExtractor, docxExtractor, mineruExtractor, imageTextRecognizer, parser);
    }

    private static byte[] jpegBytes() {
        return new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0x10, 'J', 'F', 'I', 'F', 0};
    }
}
