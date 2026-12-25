package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.archive.ArchiveContentProcessor;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.storage.StorageProvider;
import org.junit.jupiter.api.BeforeEach;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class MaterialPreprocessServiceTest {
    private static final long MATERIAL_ID = 3L;

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final ExtractionService extractionService = mock(ExtractionService.class);
    private final QuestionExtractionService questionExtractionService = mock(QuestionExtractionService.class);
    private final VideoTranscriptionService transcriptionService = mock(VideoTranscriptionService.class);
    private final FrameOcrService frameOcrService = mock(FrameOcrService.class);
    private final VideoSummaryService summaryService = mock(VideoSummaryService.class);
    private final VideoEmphasisService emphasisService = mock(VideoEmphasisService.class);
    private final PreprocessProducer producer = mock(PreprocessProducer.class);
    private final MaterialIndexService indexService = mock(MaterialIndexService.class);
    private final PdfPageRenderService pdfPageRenderService = mock(PdfPageRenderService.class);
    private final MaterialPreprocessService service = spy(new MaterialPreprocessService(materialMapper, storageProvider,
            extractionService, questionExtractionService, transcriptionService, frameOcrService, summaryService, producer,
            indexService, 3, "ffmpeg", "ffprobe"));
    private final Material material = new Material();

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);

        material.setId(MATERIAL_ID);
        material.setMaterialType(MaterialType.QUIZ);
        material.setObjectKey("materials/3/object");
        material.setStatus(MaterialPreprocessService.STATUS_FAILED);
        material.setPreprocessError("上一次失败");
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        service.setPdfPageRenderService(pdfPageRenderService);
    }

    @Test
    void processMarksProcessingBeforeDispatchAndClearsPreviousError() {
        service.process(MATERIAL_ID);

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(3);
        LambdaUpdateWrapper<Material> entry = updates.get(0);
        assertThat(entry.getSqlSet()).contains("status", "preprocess_error").doesNotContain("preprocess_stage");
        assertThat(entry.getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_PROCESSING, null, 1);

        assertThat(updates.get(1).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_QUESTIONS);
        assertThat(updates.get(2).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_READY,
                        MaterialPreprocessService.STAGE_DONE, null, 0);

        var order = inOrder(materialMapper, questionExtractionService);
        order.verify(materialMapper).update(isNull(), argThat(wrapper ->
                ((LambdaUpdateWrapper<Material>) wrapper).getSqlSet().contains("preprocess_error")));
        order.verify(questionExtractionService).extract(MATERIAL_ID);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void processLeavesMaterialProcessingWhileAutomaticRetriesRemain(int previousAttempts) {
        material.setPreprocessAttempt(previousAttempts);
        doThrow(new IllegalStateException("题目解析失败")).when(questionExtractionService).extract(MATERIAL_ID);

        assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID));

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(2);
        assertThat(updates.get(0).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_PROCESSING, null, previousAttempts + 1);
    }

    @Test
    void processWritesFailedWithErrorLimitedTo500CodePointsAtLastAttempt() {
        material.setPreprocessAttempt(2);
        doThrow(new IllegalStateException("😀".repeat(501))).when(questionExtractionService).extract(MATERIAL_ID);

        assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID));

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(3);
        assertThat(updates.get(0).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_PROCESSING, null, 3);
        assertThat(updates.get(2).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_FAILED, "😀".repeat(500));
    }

    @Test
    void processMarksFailedImmediatelyAtFirstAttemptWhenMaxAttemptsIsOne() {
        MaterialPreprocessService singleAttemptService = new MaterialPreprocessService(materialMapper, storageProvider,
                extractionService, questionExtractionService, transcriptionService, frameOcrService, summaryService,
                producer, indexService, 1, "ffmpeg", "ffprobe");
        doThrow(new IllegalStateException("未配置语音转写模型")).when(questionExtractionService).extract(MATERIAL_ID);

        assertThrows(IllegalStateException.class, () -> singleAttemptService.process(MATERIAL_ID));

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(3);
        assertThat(updates.get(0).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_PROCESSING, null, 1);
        assertThat(updates.get(1).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_QUESTIONS);
        assertThat(updates.get(2).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_FAILED, "未配置语音转写模型");
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"LECTURE_PDF", "SLIDE"})
    void processExtractsExamplesAfterDocumentBlocksAndThenMarksReady(MaterialType type) {
        material.setMaterialType(type);
        when(extractionService.extract(MATERIAL_ID))
                .thenReturn(new ExtractionService.ExtractionResult(MATERIAL_ID, 1, 1));

        service.process(MATERIAL_ID);

        var order = inOrder(extractionService, questionExtractionService);
        order.verify(extractionService).extract(MATERIAL_ID);
        order.verify(questionExtractionService).extractExamplesFromBlocks(material);

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(4);
        assertThat(updates.get(1).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_EXTRACT);
        assertThat(updates.get(2).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_QUESTIONS);
        assertThat(updates.get(3).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_READY,
                        MaterialPreprocessService.STAGE_DONE, null, 0);
        assertThat(updates.get(3).getSqlSegment()).contains("object_key =");
        assertThat(updates.get(3).getParamNameValuePairs().values()).contains(material.getObjectKey());
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"LECTURE_PDF", "PAST_EXAM"})
    void processImportsGbkArchiveBeforeExtractingAndMarksTheCleanedObjectReady(MaterialType type) throws IOException {
        material.setMaterialType(type);
        String sourceKey = prepareGbkArchive();
        String cleanedKey = sourceKey + "/content.md";
        when(extractionService.extract(MATERIAL_ID))
                .thenReturn(new ExtractionService.ExtractionResult(MATERIAL_ID, 1, 1));

        service.process(MATERIAL_ID);

        assertThat(material.getObjectKey()).isEqualTo(cleanedKey);
        assertThat(material.getStatus()).isEqualTo(MaterialPreprocessService.STATUS_PROCESSING);
        var order = inOrder(storageProvider, extractionService, questionExtractionService, indexService, materialMapper);
        order.verify(storageProvider).putObject(eq(cleanedKey), any(), anyLong(), eq("text/markdown"));
        if (type == MaterialType.LECTURE_PDF) {
            order.verify(extractionService).extract(MATERIAL_ID);
            order.verify(questionExtractionService).extractExamplesFromBlocks(material);
        } else {
            order.verify(questionExtractionService).extract(MATERIAL_ID);
        }
        order.verify(indexService).indexMaterial(MATERIAL_ID);
        order.verify(materialMapper).update(isNull(), argThat(wrapper -> {
            var update = (LambdaUpdateWrapper<Material>) wrapper;
            update.getSqlSet();
            update.getSqlSegment();
            return update.getParamNameValuePairs().values().containsAll(
                    List.of(cleanedKey, MaterialPreprocessService.STATUS_READY, MaterialPreprocessService.STAGE_DONE));
        }));
    }

    @Test
    void processRetriesDownstreamWorkWithPersistedMarkdownAfterArchiveImport() throws IOException {
        material.setMaterialType(MaterialType.PAST_EXAM);
        String sourceKey = prepareGbkArchive();
        String cleanedKey = sourceKey + "/content.md";
        when(questionExtractionService.extract(MATERIAL_ID))
                .thenThrow(new IllegalStateException("题目解析失败"))
                .thenReturn(new QuestionExtractionService.QuestionExtractionResult(MATERIAL_ID, 1));

        assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID));
        assertThat(material.getObjectKey()).isEqualTo(cleanedKey);
        service.process(MATERIAL_ID);

        verify(storageProvider).getObject(sourceKey);
        verify(storageProvider).putObject(eq(cleanedKey), any(), anyLong(), eq("text/markdown"));
        verify(questionExtractionService, times(2)).extract(MATERIAL_ID);
        verify(indexService).indexMaterial(MATERIAL_ID);
    }

    @Test
    void processRetriesWhenReplacingLectureExamplesFails() {
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(extractionService.extract(MATERIAL_ID))
                .thenReturn(new ExtractionService.ExtractionResult(MATERIAL_ID, 1, 1));
        doThrow(new IllegalStateException("写入题目失败"))
                .when(questionExtractionService).extractExamplesFromBlocks(material);

        assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID));

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(3);
        assertThat(updates.get(2).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_QUESTIONS);
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"LECTURE_PDF", "SLIDE"})
    void processThrowsWhenDocumentHasNoBlocks(MaterialType type) {
        material.setMaterialType(type);
        when(extractionService.extract(MATERIAL_ID))
                .thenReturn(new ExtractionService.ExtractionResult(MATERIAL_ID, 0, 1));

        var exception = assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID));

        assertThat(exception).hasMessage("未从文档中提取到文本，请检查扫描件或加密文件");
        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(2);
        assertThat(updates.get(1).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_EXTRACT);
        verifyNoInteractions(questionExtractionService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void processReusesSavedSegmentsAndKeepsCompatibleMp4(boolean hasAudio) {
        mockVideoProbe("mp4", "h264", hasAudio);
        when(transcriptionService.hasSegments(MATERIAL_ID)).thenReturn(true);
        when(materialMapper.update(isNull(), any())).thenReturn(1);

        service.process(MATERIAL_ID);

        verify(transcriptionService, never()).transcribe(MATERIAL_ID);
        verify(service, never()).run(argThat(command -> "ffmpeg".equals(command.get(0))));
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
        var order = inOrder(frameOcrService, summaryService, indexService);
        order.verify(frameOcrService).extract(MATERIAL_ID);
        order.verify(summaryService).generate(MATERIAL_ID);
        order.verify(indexService).indexMaterial(MATERIAL_ID);

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(5);
        assertThat(updates.get(1).getParamNameValuePairs().values()).containsExactly(MaterialPreprocessService.STAGE_TRANSCODE);
        assertThat(updates.get(2).getParamNameValuePairs().values()).containsExactly(MaterialPreprocessService.STAGE_FRAMES);
        assertThat(updates.get(3).getParamNameValuePairs().values()).containsExactly(MaterialPreprocessService.STAGE_SUMMARY);
        assertThat(updates.get(4).getParamNameValuePairs().values()).containsExactlyInAnyOrder(
                MaterialPreprocessService.STATUS_READY, MaterialPreprocessService.STAGE_DONE, null, 0);
    }

    @Test
    void processTranscodesSilentVideoWithSavedSegmentsWithoutAddingAudio() {
        mockVideoProbe("matroska,webm", "vp9", false);
        when(transcriptionService.hasSegments(MATERIAL_ID)).thenReturn(true);
        doAnswer(invocation -> {
            List<String> command = invocation.getArgument(0);
            assertThat(command).containsSubsequence("-c:v", "libx264", "-an").doesNotContain("-c:a");
            Files.write(Path.of(command.get(command.size() - 1)), new byte[]{2});
            return "";
        }).when(service).run(argThat(command -> "ffmpeg".equals(command.get(0))));

        service.process(MATERIAL_ID);

        verify(storageProvider).putObject(eq(material.getObjectKey()), any(), eq(1L), eq("video/mp4"));
        verify(transcriptionService, never()).transcribe(MATERIAL_ID);
        verify(frameOcrService).extract(MATERIAL_ID);
    }

    @Test
    void processRejectsSilentVideoWithoutSavedSegments() {
        mockVideoProbe("mp4", "h264", false);
        material.setPreprocessAttempt(2);

        assertThat(assertThrows(IllegalStateException.class, () -> service.process(MATERIAL_ID)))
                .hasMessage("视频没有音频轨");

        verify(transcriptionService, never()).transcribe(MATERIAL_ID);
        verify(service, never()).run(argThat(command -> "ffmpeg".equals(command.get(0))));
        verifyNoInteractions(frameOcrService, summaryService, indexService);
        assertThat(captureUpdates(3).get(2).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_FAILED, "视频没有音频轨");
    }

    @Test
    void processTranscribesVideoWithAudioWhenNoSegmentsExist() {
        mockVideoProbe("mp4", "h264", true);

        service.process(MATERIAL_ID);

        var order = inOrder(transcriptionService, frameOcrService);
        order.verify(transcriptionService).hasSegments(MATERIAL_ID);
        order.verify(transcriptionService).transcribe(MATERIAL_ID);
        order.verify(frameOcrService).extract(MATERIAL_ID);
        assertThat(captureUpdates(6).get(2).getParamNameValuePairs().values())
                .containsExactly(MaterialPreprocessService.STAGE_TRANSCRIBE);
    }

    @Test
    void requeueSkipsMaterialAlreadyProcessing() {
        when(materialMapper.update(isNull(), any())).thenReturn(0);

        service.requeue(MATERIAL_ID);

        assertThat(captureUpdates(1).get(0).getSqlSegment()).contains("status <>");
        verifyNoInteractions(producer);
    }

    @Test
    void requeuePublishesOnceWhenMaterialIsNotProcessing() {
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        service.requeue(MATERIAL_ID);

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(1);
        assertThat(updates.get(0).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_PROCESSING, null, null, 0);
        verify(producer).publish(new PreprocessMessage(MATERIAL_ID));
    }

    @Test
    void requeueLeavesMaterialFailedIfPublishingStillFails() {
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        doThrow(new IllegalStateException("RabbitMQ unavailable"))
                .when(producer).publish(new PreprocessMessage(MATERIAL_ID));

        service.requeue(MATERIAL_ID);

        assertThat(captureUpdates(2).get(1).getParamNameValuePairs().values())
                .containsExactlyInAnyOrder(MaterialPreprocessService.STATUS_FAILED, "预处理入队失败，请重试");
    }

    @Test
    void processSchedulesPageRenderAfterDocumentBecomesReady() {
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(extractionService.extract(MATERIAL_ID))
                .thenReturn(new ExtractionService.ExtractionResult(MATERIAL_ID, 1, 3));

        service.process(MATERIAL_ID);

        var order = inOrder(materialMapper, pdfPageRenderService);
        order.verify(materialMapper, times(4)).update(isNull(), any());
        order.verify(pdfPageRenderService).renderPagesAsync(MATERIAL_ID);
    }

    @Test
    void processSkipsPageRenderForVideo() {
        mockVideoProbe("mp4", "h264", true);
        when(transcriptionService.hasSegments(MATERIAL_ID)).thenReturn(true);

        service.process(MATERIAL_ID);

        verify(pdfPageRenderService, never()).renderPagesAsync(anyLong());
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"PAST_EXAM", "QUIZ", "ASSIGNMENT"})
    void refreshAfterOcrReextractsQuestionsAndRefreshesIndex(MaterialType type) {
        material.setMaterialType(type);

        service.refreshAfterOcr(MATERIAL_ID);

        var order = inOrder(questionExtractionService, indexService);
        order.verify(questionExtractionService).extract(MATERIAL_ID);
        order.verify(indexService).indexMaterial(MATERIAL_ID);
    }

    @Test
    void refreshAfterOcrRefreshesLectureExamplesAndIndex() {
        material.setMaterialType(MaterialType.LECTURE_PDF);

        service.refreshAfterOcr(MATERIAL_ID);

        var order = inOrder(questionExtractionService, indexService);
        order.verify(questionExtractionService).extractExamplesFromBlocks(material);
        order.verify(indexService).indexMaterial(MATERIAL_ID);
    }

    @Test
    void processVideoGeneratesEmphasisAfterSummaryAndBeforeIndexing() {
        mockVideoProbe("mp4", "h264", true);
        when(transcriptionService.hasSegments(MATERIAL_ID)).thenReturn(true);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        service.setVideoEmphasisService(emphasisService);

        service.process(MATERIAL_ID);

        var order = inOrder(summaryService, emphasisService, indexService);
        order.verify(summaryService).generate(MATERIAL_ID);
        order.verify(emphasisService).generate(MATERIAL_ID);
        order.verify(indexService).indexMaterial(MATERIAL_ID);
        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(5);
        assertThat(updates.get(4).getParamNameValuePairs().values()).containsExactlyInAnyOrder(
                MaterialPreprocessService.STATUS_READY, MaterialPreprocessService.STAGE_DONE, null, 0);
    }

    @Test
    void processVideoStaysReadyWhenEmphasisGenerationFails() {
        mockVideoProbe("mp4", "h264", true);
        when(transcriptionService.hasSegments(MATERIAL_ID)).thenReturn(true);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        service.setVideoEmphasisService(emphasisService);
        doThrow(new IllegalStateException("重点提炼失败")).when(emphasisService).generate(MATERIAL_ID);

        service.process(MATERIAL_ID);

        verify(emphasisService).generate(MATERIAL_ID);
        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(5);
        assertThat(updates.get(4).getParamNameValuePairs().values()).containsExactlyInAnyOrder(
                MaterialPreprocessService.STATUS_READY, MaterialPreprocessService.STAGE_DONE, null, 0);
    }

    private void mockVideoProbe(String format, String codec, boolean hasAudio) {
        material.setMaterialType(MaterialType.VIDEO);
        when(storageProvider.getObject(material.getObjectKey()))
                .thenAnswer(invocation -> new ByteArrayInputStream(new byte[]{1}));
        String audioStream = hasAudio ? ", {\"codec_type\":\"audio\",\"codec_name\":\"aac\"}" : "";
        String metadata = """
                {"streams":[{"codec_type":"video","codec_name":"%s"}%s],"format":{"format_name":"%s"}}
                """.formatted(codec, audioStream, format);
        doReturn(metadata).when(service).run(argThat(command -> "ffprobe".equals(command.get(0))));
    }

    private String prepareGbkArchive() throws IOException {
        service.setArchiveImportService(new ArchiveImportService(materialMapper, mock(MaterialBlockMapper.class),
                storageProvider, new ArchiveContentProcessor(), mock(MaterialService.class)));
        String sourceKey = material.getObjectKey();
        byte[] zip = ArchiveImportServiceTest.chineseArchive(Charset.forName("GBK"),
                "# 试卷\n1. 请说明线程与进程的区别。", null);
        when(storageProvider.getObject(sourceKey)).thenReturn(new ByteArrayInputStream(zip));
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        return sourceKey;
    }

    private List<LambdaUpdateWrapper<Material>> captureUpdates(int expected) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<Material>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(materialMapper, times(expected)).update(isNull(), captor.capture());
        return captor.getAllValues().stream()
                .map(wrapper -> (LambdaUpdateWrapper<Material>) wrapper)
                .toList();
    }
}
