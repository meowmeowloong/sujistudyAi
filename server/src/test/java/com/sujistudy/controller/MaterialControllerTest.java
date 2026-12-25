package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService;
import com.sujistudy.service.FrameOcrService;
import com.sujistudy.service.MaterialPreprocessService;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.QuotaExhaustedException;
import com.sujistudy.service.QuotaService;
import com.sujistudy.service.VideoSummaryService;
import com.sujistudy.service.VideoSummaryService.SentenceView;
import com.sujistudy.service.VideoSummaryService.SummaryView;
import com.sujistudy.service.VideoTranscriptionService;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import com.sujistudy.videoimport.VideoUrlImportService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class MaterialControllerTest {
    private static final String MATERIAL_RATE_KEY = "sujistudy:guard:material:{7}:rate";

    @Mock
    private MaterialService materialService;

    @Mock
    private ExtractionService extractionService;

    @Mock
    private MaterialPreprocessService preprocessService;

    @Mock
    private VideoSummaryService summaryService;

    @Mock
    private VideoUrlImportService videoUrlImportService;

    @Mock
    private VideoTranscriptionService transcriptionService;

    @Mock
    private FrameOcrService frameOcrService;

    @Mock
    private StringRedisTemplate guardRedis;

    @Mock
    private QuotaService quotaService;

    @Mock
    private ChatModelFactory chatModelFactory;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
        mockMvc = MockMvcBuilders.standaloneSetup(
                new MaterialController(materialService, extractionService, null, null, preprocessService),
                new VideoSummaryController(materialService, summaryService),
                new VideoUrlImportController(videoUrlImportService)).build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void returnsCreatedMaterial() throws Exception {
        Material material = new Material();
        material.setId(1L);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setTitle("第1章");
        material.setStatus("CREATED");
        when(materialService.create("LECTURE_PDF", "第1章", 7L)).thenReturn(material);

        mockMvc.perform(post("/api/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"LECTURE_PDF","title":"第1章"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.status").value("CREATED"));
    }

    @Test
    void returnsBadRequestWhenMaterialTypeIsInvalid() throws Exception {
        when(materialService.create("INVALID", "第1章", 7L))
                .thenThrow(new IllegalArgumentException("材料类型无效"));

        mockMvc.perform(post("/api/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"INVALID","title":"第1章"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("""
                        {"error":"材料类型无效"}
                """, true));
    }

    @Test
    void createsMaterialWithNormalizedOcrPagesSpec() throws Exception {
        Material material = new Material();
        material.setId(2L);
        material.setMaterialType(MaterialType.LECTURE_PDF);
        material.setTitle("第1章");
        material.setOcrPagesSpec("1-5,8");
        when(materialService.create("LECTURE_PDF", "第1章", 7L, "1-5,8")).thenReturn(material);

        mockMvc.perform(post("/api/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"LECTURE_PDF","title":"第1章","ocrPagesSpec":" 1 - 5 ， 8 "}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(2))
                .andExpect(jsonPath("$.ocrPagesSpec").value("1-5,8"));

        verify(materialService).create("LECTURE_PDF", "第1章", 7L, "1-5,8");
    }

    @Test
    void rejectsInvalidOcrPagesSpecOnCreate() throws Exception {
        mockMvc.perform(post("/api/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"LECTURE_PDF","title":"第1章","ocrPagesSpec":"5-2"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("页码")));

        verifyNoInteractions(materialService);
    }

    @Test
    void createMaterialRequestKeepsLegacyFourArgumentConstructor() {
        var request = new MaterialController.CreateMaterialRequest("第1章", MaterialType.PAST_EXAM, "a.pdf", 100L);

        assertThat(request.type()).isEqualTo("PAST_EXAM");
        assertThat(request.title()).isEqualTo("第1章");
        assertThat(request.fileName()).isEqualTo("a.pdf");
        assertThat(request.fileSize()).isEqualTo(100L);
        assertThat(request.ocrPagesSpec()).isNull();
    }

    @Test
    void ocrPagesRecognizesRequestedPagesForPdfMaterial() throws Exception {
        Material material = pdfMaterial(MaterialType.LECTURE_PDF, "READY");
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);
        when(quotaService.admit(7L)).thenReturn(new QuotaService.Admission(5, false));
        when(chatModelFactory.withCurrent(eq(false), any())).thenAnswer(invocation ->
                ((Supplier<?>) invocation.getArgument(1)).get());
        when(extractionService.ocrPages(1L, "2-3"))
                .thenReturn(new ExtractionService.PageOcrResult(material, List.of(2, 3), 4));

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":" 2 - 3 "}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.material.id").value(1))
                .andExpect(jsonPath("$.processedPages[0]").value(2))
                .andExpect(jsonPath("$.processedPages[1]").value(3))
                .andExpect(jsonPath("$.updatedBlocks").value(4));

        verify(quotaService).admit(7L);
        verify(extractionService).ocrPages(1L, "2-3");
        verify(preprocessService).refreshAfterOcr(1L);
    }

    @Test
    void ocrPagesReturns429WhenQuotaIsExhausted() throws Exception {
        Material material = pdfMaterial(MaterialType.PAST_EXAM, "READY");
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);
        when(quotaService.admit(7L)).thenThrow(new QuotaExhaustedException());

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":"1"}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("QUOTA_EXHAUSTED"));

        verifyNoInteractions(extractionService, preprocessService);
    }

    @Test
    void ocrPagesRejectsForeignMaterialBeforeAdmission() throws Exception {
        when(materialService.requireOwned(1L, 7L))
                .thenThrow(new ExtractionService.MaterialNotFoundException("材料不存在"));

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":"1"}
                                """))
                .andExpect(status().isNotFound());

        verifyNoInteractions(quotaService, extractionService, preprocessService);
    }

    @Test
    void ocrPagesRejectsNonPdfMaterials() throws Exception {
        Material video = pdfMaterial(MaterialType.VIDEO, "READY");
        when(materialService.requireOwned(1L, 7L)).thenReturn(video);

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":"1"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("PDF")));

        verifyNoInteractions(quotaService, extractionService, preprocessService);
    }

    @Test
    void ocrPagesRejectsProcessingMaterial() throws Exception {
        Material material = pdfMaterial(MaterialType.QUIZ, "PROCESSING");
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":"1"}
                                """))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(quotaService, extractionService, preprocessService);
    }

    @Test
    void ocrPagesRejectsInvalidPagesSpecBeforeQuotaAdmission() throws Exception {
        Material material = pdfMaterial(MaterialType.LECTURE_PDF, "READY");
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);

        ocrMvc().perform(post("/api/materials/1/ocr-pages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pagesSpec":"1,,3"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("页码")));

        verifyNoInteractions(quotaService, extractionService, preprocessService);
    }

    private static Material pdfMaterial(MaterialType type, String status) {
        Material material = new Material();
        material.setId(1L);
        material.setMaterialType(type);
        material.setStatus(status);
        material.setObjectKey("materials/1/object");
        return material;
    }

    private MockMvc ocrMvc() {
        return MockMvcBuilders.standaloneSetup(new MaterialController(materialService, extractionService,
                transcriptionService, frameOcrService, preprocessService, quotaService, chatModelFactory)).build();
    }

    @Test
    void foreignMaterialReturns404BeforeExtraction() throws Exception {
        when(materialService.requireOwned(1L, 7L))
                .thenThrow(new ExtractionService.MaterialNotFoundException("材料不存在"));

        mockMvc.perform(get("/api/materials/1/blocks"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("材料不存在"));
        verifyNoInteractions(extractionService);
    }

    @Test
    void deletesMaterialForCurrentUserAndReturnsNoContent() throws Exception {
        mockMvc.perform(delete("/api/materials/4"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        verify(materialService).delete(4L, 7L);
    }

    @Test
    void returns404WhenMaterialIsUnavailableToCurrentUser() throws Exception {
        doThrow(new ExtractionService.MaterialNotFoundException("材料不存在"))
                .when(materialService).delete(4L, 7L);

        mockMvc.perform(delete("/api/materials/4"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("材料不存在"));
    }

    @Test
    void requeuesOwnedMaterialForPreprocessing() throws Exception {
        Material material = new Material();
        material.setId(1L);
        material.setStatus("PROCESSING");
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);

        mockMvc.perform(post("/api/materials/1/prepare"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"));

        verify(preprocessService).requeue(1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"prepare", "transcribe", "extract-frames"})
    @SuppressWarnings("unchecked")
    void rejectsRepeatedMaterialActionsBeforeStartingWork(String action) throws Exception {
        when(guardRedis.execute(any(RedisScript.class),
                eq(List.of(MATERIAL_RATE_KEY, "sujistudy:guard:material:{7}:1:" + action)),
                eq("60"), eq("15"), eq("12"))).thenReturn(1L);

        guardedMvc().perform(post("/api/materials/1/" + action))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("同一材料的该操作刚刚提交，请稍后再试。"));

        verify(materialService).requireOwned(1L, 7L);
        verifyNoInteractions(preprocessService, transcriptionService, frameOcrService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void differentMaterialsAndActionsShareTheUserRateLimit() throws Exception {
        when(guardRedis.execute(any(RedisScript.class),
                eq(List.of(MATERIAL_RATE_KEY, "sujistudy:guard:material:{7}:1:prepare")),
                eq("60"), eq("15"), eq("12"))).thenReturn(0L);
        when(guardRedis.execute(any(RedisScript.class),
                eq(List.of(MATERIAL_RATE_KEY, "sujistudy:guard:material:{7}:2:transcribe")),
                eq("60"), eq("15"), eq("12"))).thenReturn(2L);
        Material row = new Material();
        row.setId(1L);
        when(materialService.requireOwned(1L, 7L)).thenReturn(row);
        MockMvc guarded = guardedMvc();

        guarded.perform(post("/api/materials/1/prepare")).andExpect(status().isOk());
        guarded.perform(post("/api/materials/2/transcribe")).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("材料处理请求过于频繁，请稍后再试。"));

        verify(preprocessService).requeue(1L);
        verifyNoInteractions(transcriptionService);
    }

    @Test
    void checksMaterialOwnershipBeforeTouchingGuard() throws Exception {
        when(materialService.requireOwned(1L, 7L))
                .thenThrow(new ExtractionService.MaterialNotFoundException("材料不存在"));

        guardedMvc().perform(post("/api/materials/1/prepare")).andExpect(status().isNotFound());

        verifyNoInteractions(guardRedis, preprocessService);
    }

    private MockMvc guardedMvc() {
        var guard = new OperationGuardService(Optional.of(guardRedis), 20, 2, 720, 15, 12, 15);
        return MockMvcBuilders.standaloneSetup(new MaterialController(materialService, extractionService,
                transcriptionService, frameOcrService, preprocessService, guard)).build();
    }

    @Test
    void importsVideoFromUrlForCurrentUser() throws Exception {
        Material material = new Material();
        material.setId(3L);
        material.setMaterialType(MaterialType.VIDEO);
        material.setStatus("PROCESSING");
        when(videoUrlImportService.importVideo("https://video.jlu.edu.cn/a.mp4", "第一讲", 7L))
                .thenReturn(material);

        mockMvc.perform(post("/api/materials/import-video")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url":"https://video.jlu.edu.cn/a.mp4","title":"第一讲"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(3))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }

    @Test
    void videoUrlImportReturns404InCloudMode() throws Exception {
        when(videoUrlImportService.importVideo("https://video.jlu.edu.cn/a.mp4", null, 7L))
                .thenThrow(new VideoImportUnsupportedException("仅本地版支持从吉大平台链接导入"));

        mockMvc.perform(post("/api/materials/import-video")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url":"https://video.jlu.edu.cn/a.mp4"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("仅本地版支持从吉大平台链接导入"));
    }

    @Test
    void summaryRoutesRejectForeignMaterialsBeforeReadingOrGenerating() throws Exception {
        when(materialService.requireOwned(1L, 7L))
                .thenThrow(new ExtractionService.MaterialNotFoundException("材料不存在"));

        mockMvc.perform(get("/api/materials/1/summary")).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/materials/1/summary/regenerate")).andExpect(status().isNotFound());
        verifyNoInteractions(summaryService);
    }

    @Test
    void summaryRegenerationRejectsOwnedDocuments() throws Exception {
        Material material = new Material();
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(materialService.requireOwned(1L, 7L)).thenReturn(material);

        mockMvc.perform(post("/api/materials/1/summary/regenerate")).andExpect(status().isBadRequest());
        verifyNoInteractions(summaryService);
    }

    @Test
    void summaryRegenerationReturnsResultAfterGeneratingForOwnedVideo() throws Exception {
        Material video = new Material();
        video.setMaterialType(MaterialType.VIDEO);
        when(materialService.requireOwned(1L, 7L)).thenReturn(video);
        when(summaryService.get(1L)).thenReturn(new SummaryView("READY", null,
                List.of(new SentenceView("总结句子。", 4000L, 6000L))));

        mockMvc.perform(post("/api/materials/1/summary/regenerate")).andExpect(status().isOk())
                .andExpect(content().json("""
                        {"status":"READY","error":null,"sentences":[{"text":"总结句子。","startMs":4000,"endMs":6000}]}
                        """, true));

        var order = inOrder(materialService, summaryService);
        order.verify(materialService).requireOwned(1L, 7L);
        order.verify(summaryService).generate(1L);
        order.verify(summaryService).get(1L);
    }
}
