package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.extract.HeuristicQuestionExtractor;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class QuestionExtractionServiceTest {

    private static final long MATERIAL_ID = 5L;
    private static final String OBJECT_KEY = "materials/5/object";
    private static final byte[] PPTX_BYTES = pptxPackage();

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final QuestionMapper questionMapper = mock(QuestionMapper.class);
    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final ExtractionService extractionService = mock(ExtractionService.class);
    private final PptxImageTextService pptxImageTextService = mock(PptxImageTextService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final QuestionExtractionService service = new QuestionExtractionService(
            materialMapper, questionMapper, materialBlockMapper, storageProvider,
            new HeuristicQuestionExtractor(), extractionService, pptxImageTextService, transactionManager);

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);
        TableInfoHelper.initTableInfo(assistant, Question.class);
        when(transactionManager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());

        stubMaterial(MaterialType.QUIZ);
    }

    @Test
    void buildsQuestionsFromParagraphAndTableBlocksWithoutParsingAgain() {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                block("PARAGRAPH", "1. 以下哪个协议属于传输层？"),
                block("TABLE", "A. IP"),
                block("TABLE", "B. TCP"),
                block("PARAGRAPH", "答案：B")
        ));

        QuestionExtractionService.QuestionExtractionResult result = service.extract(MATERIAL_ID);

        assertThat(result.questionCount()).isEqualTo(1);
        verifyNoInteractions(extractionService);
        verify(storageProvider, never()).getObject(any());

        ArgumentCaptor<Question> captor = ArgumentCaptor.forClass(Question.class);
        verify(questionMapper).insert(captor.capture());
        Question question = captor.getValue();
        assertThat(question.getQuestionNo()).isEqualTo("1");
        assertThat(question.getSourceType()).isEqualTo(MaterialType.QUIZ);
        assertThat(question.getStem()).isNotBlank();
        assertThat(question.getAnswer()).isEqualTo("B");
        assertThat(question.getOptionsJson()).contains("\"A\"").contains("\"B\"");
    }

    @Test
    void buildsQuestionsFromTitleAndParagraphBlocks() {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                blockAt(0, "TITLE", "1. 以下哪个协议属于传输层？"),
                blockAt(1, "PARAGRAPH", "A. IP\nB. TCP\nC. HTTP\nD. FTP")
        ));

        QuestionExtractionService.QuestionExtractionResult result = service.extract(MATERIAL_ID);

        assertThat(result.questionCount()).isEqualTo(1);
        ArgumentCaptor<Question> captor = ArgumentCaptor.forClass(Question.class);
        verify(questionMapper).insert(captor.capture());
        Question question = captor.getValue();
        assertThat(question.getQuestionNo()).isEqualTo("1");
        assertThat(question.getOptionsJson().split("\"label\"")).hasSize(5);
    }

    @Test
    void parsesPptxOnceWhenMaterialHasNoBlocks() {
        when(materialBlockMapper.selectList(any()))
                .thenReturn(List.<MaterialBlock>of(), List.of(
                        block("PARAGRAPH", "1. 以下哪个协议属于传输层？"),
                        block("TABLE", "A. IP"),
                        block("TABLE", "B. TCP")
                ));
        when(storageProvider.getObject(OBJECT_KEY)).thenAnswer(invocation ->
                new ByteArrayInputStream(PPTX_BYTES));

        QuestionExtractionService.QuestionExtractionResult result = service.extract(MATERIAL_ID);

        verify(extractionService).extract(MATERIAL_ID);
        assertThat(result.questionCount()).isEqualTo(1);
        verify(questionMapper).insert(any(Question.class));
    }

    @ParameterizedTest
    @CsvSource({"IMAGE, images/example.jpg", "PARAGRAPH, ' '"})
    void reparsesDocumentWhenCachedBlocksDoNotContainUsableText(String type, String text) {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(block(type, text)),
                List.of(block("PARAGRAPH", "1. 以下哪个协议属于传输层？\nA. IP\nB. TCP")));
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(
                new ByteArrayInputStream(PPTX_BYTES));

        assertThat(service.extract(MATERIAL_ID).questionCount()).isEqualTo(1);

        verify(extractionService).extract(MATERIAL_ID);
    }

    @Test
    void rejectsUnknownBinaryContainer() {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of());
        when(storageProvider.getObject(OBJECT_KEY)).thenAnswer(invocation ->
                new ByteArrayInputStream(xlsxPackage()));

        assertThatThrownBy(() -> service.extract(MATERIAL_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("无法识别的 ZIP 包，请确认是 .docx 或 .pptx");
        verifyNoInteractions(extractionService);
        verifyNoInteractions(questionMapper);
    }

    @Test
    void rejectsMaterialWithoutExtractableText() {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of());
        when(storageProvider.getObject(OBJECT_KEY)).thenAnswer(invocation ->
                new ByteArrayInputStream("   ".getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> service.extract(MATERIAL_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未从文档中提取到文本");
        verifyNoInteractions(extractionService);
        verifyNoInteractions(questionMapper);
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"QUIZ", "ASSIGNMENT"})
    void keepsPlainTextMaterialsWorking(MaterialType type) {
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material(type));
        when(materialBlockMapper.selectList(any())).thenReturn(List.of());
        when(storageProvider.getObject(OBJECT_KEY)).thenAnswer(invocation ->
                new ByteArrayInputStream("1. 以下哪个协议属于传输层？\nA. IP\nB. TCP".getBytes(StandardCharsets.UTF_8)));

        QuestionExtractionService.QuestionExtractionResult result = service.extract(MATERIAL_ID);

        assertThat(result.questionCount()).isEqualTo(1);
        verifyNoInteractions(extractionService);
        var captor = ArgumentCaptor.forClass(Question.class);
        verify(questionMapper).insert(captor.capture());
        assertThat(captor.getValue().getSourceType()).isEqualTo(type);
    }

    @Test
    void recognizesPastExamImageBlocksBeforeExtractingQuestions() {
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material(MaterialType.PAST_EXAM));
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                blockAt(0, "PARAGRAPH", "1. 以下哪个协议属于传输层？\nA. IP\nB. TCP"),
                blockAt(1, "IMAGE", "")));
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(PPTX_BYTES));

        QuestionExtractionService.QuestionExtractionResult result = service.extract(MATERIAL_ID);

        assertThat(result.questionCount()).isEqualTo(1);
        verify(pptxImageTextService).recognize(eq(MATERIAL_ID), any(byte[].class), eq(MaterialType.PAST_EXAM));
        var captor = ArgumentCaptor.forClass(Question.class);
        verify(questionMapper).insert(captor.capture());
        assertThat(captor.getValue().getSourceType()).isEqualTo(MaterialType.PAST_EXAM);
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"LECTURE_PDF", "SLIDE"})
    void extractsMarkedAndNumberedExamplesWithOptionsButWithoutSolutions(MaterialType type) {
        stubMaterial(type);
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                blockAt(0, "TITLE", "**例1：**"),
                blockAt(1, "IMAGE", "images/figure.png"),
                blockAt(2, "PARAGRAPH", "IP地址：192.168.100.5\n子网掩码：255.255.255.0"),
                blockAt(3, "PARAGRAPH", "计算：\n首先看出是C类地址"),
                blockAt(4, "PARAGRAPH", "**2. 以下哪个协议提供可靠传输？**\nA. TCP\nB. UDP\n答案：A"),
                blockAt(5, "PARAGRAPH", "例题 3. 已知 A 到 B 的链路速率为\n100 Mbps，求传输一个帧的时间。 答案：略\n下文为解答过程。"),
                blockAt(6, "PARAGRAPH", "例题4：太短")));

        var result = service.extract(MATERIAL_ID);

        assertThat(result.questionCount()).isEqualTo(3);
        var captor = ArgumentCaptor.forClass(Question.class);
        var order = inOrder(transactionManager, materialMapper, questionMapper);
        order.verify(transactionManager).getTransaction(any());
        order.verify(materialMapper).selectOne(argThat(query ->
                query.getSqlSegment().endsWith("FOR UPDATE")));
        order.verify(questionMapper).delete(any());
        order.verify(questionMapper, times(3)).insert(captor.capture());
        order.verify(transactionManager).commit(any());
        assertThat(captor.getAllValues()).extracting(Question::getQuestionNo).containsExactly("1", "2", "3");
        assertThat(captor.getAllValues()).extracting(Question::getStem).containsExactly(
                "IP地址：192.168.100.5\n子网掩码：255.255.255.0",
                "以下哪个协议提供可靠传输？", "已知 A 到 B 的链路速率为\n100 Mbps，求传输一个帧的时间。");
        assertThat(captor.getAllValues()).allSatisfy(question -> {
            assertThat(question.getSourceType()).isEqualTo(type);
            assertThat(question.getAnswer()).isNull();
            assertThat(question.getImageRefsJson()).isNull();
        });
        assertThat(captor.getAllValues().get(1).getQuestionType()).isEqualTo("CHOICE");
        assertThat(captor.getAllValues().get(1).getOptionsJson()).contains("TCP", "UDP");
        verifyNoInteractions(extractionService, pptxImageTextService, storageProvider);
    }

    @Test
    void replacesOnReextractionAndClearsLectureQuestionsWhenOnlyOneUsableExampleRemains() {
        stubMaterial(MaterialType.LECTURE_PDF);
        var examples = List.of(block("PARAGRAPH", "**1. TCP如何建立连接？**\n例题2：传输时延计算"));
        when(materialBlockMapper.selectList(any())).thenReturn(examples, examples,
                List.of(block("PARAGRAPH", "1. TCP如何建立连接？\n例题2：时 延 算 法")));

        assertThat(service.extract(MATERIAL_ID).questionCount()).isEqualTo(2);
        assertThat(service.extract(MATERIAL_ID).questionCount()).isEqualTo(2);
        assertThat(service.extract(MATERIAL_ID).questionCount()).isZero();

        var order = inOrder(questionMapper);
        var captor = ArgumentCaptor.forClass(Question.class);
        order.verify(questionMapper).delete(any());
        order.verify(questionMapper, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues()).extracting(Question::getQuestionType).containsOnly("UNKNOWN");
        order.verify(questionMapper).delete(any());
        order.verify(questionMapper, times(2)).insert(any(Question.class));
        order.verify(questionMapper).delete(any());
        order.verifyNoMoreInteractions();
    }

    @Test
    void ignoresNarrativeParagraphsAndNumberedNotesInLectures() {
        stubMaterial(MaterialType.LECTURE_PDF);
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(block("PARAGRAPH", """
                1. 采样频率：每秒对信号进行采样的次数。
                2. 数学表达式：按照采样定理确定采样频率。
                1.2.3 网络层概述
                10.0.0.0 — 10.255.255.255
                1. 多个IP地址必须共享相同的高位比特。
                1. 解释型语言逐行解释执行。
                2. 比较运算符可以返回布尔值。
                2、
                传输层位于网络层和应用层之间。
                """)));

        assertThat(service.extract(MATERIAL_ID).questionCount()).isZero();

        verify(questionMapper).delete(any());
        verify(questionMapper, never()).insert(any(Question.class));
    }

    @Test
    void treatsAlreadyParsedSlideWithoutUsableTextAsHavingNoExamples() {
        Material slide = stubMaterial(MaterialType.SLIDE);
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                blockAt(0, "IMAGE", "images/figure.png"), blockAt(1, "PARAGRAPH", "   ")));

        assertThat(service.extractExamplesFromBlocks(slide).questionCount()).isZero();

        verifyNoInteractions(extractionService, pptxImageTextService, storageProvider);
        verify(questionMapper).delete(any());
        verify(questionMapper, never()).insert(any(Question.class));
    }

    @Test
    void keepsReplacementUploadQuestionsWhenLectureExtractionFinishesForAnOldObject() {
        Material previous = stubMaterial(MaterialType.LECTURE_PDF);
        Material replacement = material(MaterialType.LECTURE_PDF);
        replacement.setObjectKey("materials/5/replacement");
        when(materialMapper.selectOne(any())).thenReturn(replacement);
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                block("PARAGRAPH", "1. TCP如何建立连接？\n2. 计算该报文的传输时延。")));

        assertThat(service.extractExamplesFromBlocks(previous).questionCount()).isZero();

        verifyNoInteractions(questionMapper);
    }

    private Material stubMaterial(MaterialType type) {
        Material material = material(type);
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(materialMapper.selectOne(any())).thenReturn(material);
        return material;
    }

    private static Material material(MaterialType type) {
        Material material = new Material();
        material.setId(MATERIAL_ID);
        material.setMaterialType(type);
        material.setObjectKey(OBJECT_KEY);
        return material;
    }

    private static byte[] pptxPackage() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("ppt/presentation.xml"));
            zip.write("<p:presentation/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        return bytes.toByteArray();
    }

    private static byte[] xlsxPackage() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("xl/workbook.xml"));
            zip.write("<workbook/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        return bytes.toByteArray();
    }

    private static MaterialBlock block(String type, String text) {
        return blockAt(0, type, text);
    }

    private static MaterialBlock blockAt(int index, String type, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(MATERIAL_ID);
        block.setBlockType(type);
        block.setBlockIndex(index);
        block.setText(text);
        return block;
    }
}
