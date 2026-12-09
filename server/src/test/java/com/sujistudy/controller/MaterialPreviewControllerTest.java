package com.sujistudy.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.User;
import com.sujistudy.extract.DocumentFormat;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.storage.MinioStorageProvider;
import com.sujistudy.storage.StorageProvider;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MaterialPreviewControllerTest {

    private static final String OBJECT_KEY = "materials/1/x";
    private static final long TOTAL = 5_000_000_000L;

    @Mock
    private MaterialService materialService;

    @Mock
    private MaterialBlockMapper materialBlockMapper;

    @Mock
    private StorageProvider storageProvider;

    private MaterialPreviewController controller;

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), MaterialBlock.class);
        UserContext.set(1L);
        controller = new MaterialPreviewController(materialService, materialBlockMapper, storageProvider);
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void previewQueryAuthenticatesOnlyForOwnedMaterial() throws Exception {
        UserContext.clear();
        var tokens = new TokenService("test-jwt-secret", 1);
        var users = mock(UserMapper.class);
        var account = new User();
        account.setTokenVersion(2);
        when(users.selectById(1L)).thenReturn(account);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AuthFilter(tokens, null, users)).build();
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(materialService.requireOwned(2L, 1L)).thenThrow(new MaterialNotFoundException("材料不存在"));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(3L);
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));
        String previewToken = tokens.issuePreview(1L, "alice", "USER", 2);

        mvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content").param("access_token", previewToken))
                .andExpect(MockMvcResultMatchers.status().isOk());
        mvc.perform(MockMvcRequestBuilders.get("/api/materials/2/content").param("access_token", previewToken))
                .andExpect(MockMvcResultMatchers.status().isNotFound());

        verify(materialService).requireOwned(1L, 1L);
        verify(materialService).requireOwned(2L, 1L);
        verify(storageProvider).getObject(OBJECT_KEY);
    }

    @Test
    void streamsWholeVideoWithoutRange() throws IOException {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);
        byte[] payload = {1, 2, 3};
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(payload));

        ResponseEntity<?> response = controller.content(1L, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertEquals(TOTAL, response.getHeaders().getContentLength());
        assertEquals(MediaType.valueOf("video/mp4"), response.getHeaders().getContentType());
        InputStreamResource body = assertInstanceOf(InputStreamResource.class, response.getBody());
        try (InputStream in = body.getInputStream()) {
            assertArrayEquals(payload, in.readAllBytes());
        }
        verify(storageProvider).getObject(OBJECT_KEY);
        verify(storageProvider, never()).getObject(anyString(), anyLong(), anyLong());
    }

    @Test
    void returnsPartialContentForBoundedRange() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);
        when(storageProvider.getObject(OBJECT_KEY, 100L, 100L)).thenReturn(new ByteArrayInputStream(new byte[100]));

        ResponseEntity<?> response = controller.content(1L, "bytes=100-199");

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("bytes 100-199/" + TOTAL, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(100L, response.getHeaders().getContentLength());
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertInstanceOf(InputStreamResource.class, response.getBody());
        verify(storageProvider).getObject(OBJECT_KEY, 100L, 100L);
    }

    @Test
    void writtenResponsePreservesRangeHeaders() throws Exception {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);
        when(storageProvider.getObject(OBJECT_KEY, 100L, 100L))
                .thenReturn(new ByteArrayInputStream(new byte[100]));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content")
                        .header(HttpHeaders.RANGE, "bytes=100-199"))
                .andExpect(MockMvcResultMatchers.status().isPartialContent())
                .andExpect(MockMvcResultMatchers.header()
                        .string(HttpHeaders.CONTENT_RANGE, "bytes 100-199/5000000000"))
                .andExpect(MockMvcResultMatchers.header().string(HttpHeaders.CONTENT_LENGTH, "100"))
                .andExpect(MockMvcResultMatchers.content().bytes(new byte[100]));
    }

    @Test
    void returnsRestOfVideoWhenEndIsMissing() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);
        when(storageProvider.getObject(OBJECT_KEY, 0L, TOTAL)).thenReturn(new ByteArrayInputStream(new byte[8]));

        ResponseEntity<?> response = controller.content(1L, "bytes=0-");

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("bytes 0-" + (TOTAL - 1) + "/" + TOTAL,
                response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(TOTAL, response.getHeaders().getContentLength());
        verify(storageProvider).getObject(OBJECT_KEY, 0L, TOTAL);
    }

    @Test
    void rejectsRangeStartingAtObjectSize() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);

        ResponseEntity<?> response = controller.content(1L, "bytes=" + TOTAL + "-");

        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.getStatusCode());
        assertEquals("bytes */" + TOTAL, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(0, ((byte[]) response.getBody()).length);
    }

    @Test
    void rejectsMalformedRange() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(TOTAL);

        ResponseEntity<?> response = controller.content(1L, "bytes=abc");

        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, response.getStatusCode());
        assertEquals("bytes */" + TOTAL, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    }

    @Test
    void streamsDocumentWithoutRangeUsingHeaderProbe() throws IOException {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        byte[] pdf = "%PDF-1.4".getBytes(StandardCharsets.UTF_8);
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn((long) pdf.length);
        when(storageProvider.getObject(OBJECT_KEY, 0L, (long) pdf.length)).thenReturn(new ByteArrayInputStream(pdf));
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(pdf));

        ResponseEntity<?> response = controller.content(1L, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertEquals(pdf.length, response.getHeaders().getContentLength());
        assertEquals(MediaType.APPLICATION_PDF, response.getHeaders().getContentType());
        InputStreamResource body = assertInstanceOf(InputStreamResource.class, response.getBody());
        try (InputStream in = body.getInputStream()) {
            assertArrayEquals(pdf, in.readAllBytes());
        }
        verify(storageProvider).getObject(OBJECT_KEY, 0L, (long) pdf.length);
        verify(storageProvider).getObject(OBJECT_KEY);
    }

    @ParameterizedTest
    @CsvSource({"课程讲义.MD, materials/1/x", "课程资料.zip, materials/1/x/content.md"})
    void servesUtf8MarkdownForUploadedAndImportedNotes(String title, String objectKey) throws Exception {
        Material note = material(MaterialType.LECTURE_PDF);
        note.setTitle(title);
        note.setObjectKey(objectKey);
        byte[] markdown = "# 课程讲义".getBytes(StandardCharsets.UTF_8);
        when(materialService.requireOwned(1L, 1L)).thenReturn(note);
        when(storageProvider.objectSize(objectKey)).thenReturn((long) markdown.length);
        when(storageProvider.getObject(objectKey, 0L, (long) markdown.length))
                .thenReturn(new ByteArrayInputStream(markdown));
        when(storageProvider.getObject(objectKey)).thenReturn(new ByteArrayInputStream(markdown));

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(MockMvcRequestBuilders.get("/api/materials/1/content"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.content().contentType("text/markdown;charset=UTF-8"))
                .andExpect(MockMvcResultMatchers.content().bytes(markdown));
    }

    @Test
    void streamsLargeNonVideoRange206WithoutLoadingWholeObject() throws IOException {
        long largeTotal = 200_000_000L;
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(largeTotal);
        byte[] head = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
        byte[] chunk = new byte[1000];
        chunk[0] = 42;
        chunk[999] = 99;
        when(storageProvider.getObject(OBJECT_KEY, 0L, 4096L)).thenReturn(new ByteArrayInputStream(head));
        when(storageProvider.getObject(OBJECT_KEY, 1000L, 1000L)).thenReturn(new ByteArrayInputStream(chunk));

        ResponseEntity<?> response = controller.content(1L, "bytes=1000-1999");

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertEquals("bytes 1000-1999/" + largeTotal, response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals(1000L, response.getHeaders().getContentLength());
        assertEquals(MediaType.APPLICATION_PDF, response.getHeaders().getContentType());
        InputStreamResource body = assertInstanceOf(InputStreamResource.class, response.getBody());
        try (InputStream in = body.getInputStream()) {
            assertArrayEquals(chunk, in.readAllBytes());
        }
        verify(storageProvider).getObject(OBJECT_KEY, 0L, 4096L);
        verify(storageProvider).getObject(OBJECT_KEY, 1000L, 1000L);
        verify(storageProvider, never()).getObject(OBJECT_KEY);
    }

    @Test
    void handlesZeroByteDocumentBoundary() throws IOException {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(0L);
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(new byte[0]));

        ResponseEntity<?> full = controller.content(1L, null);
        assertEquals(HttpStatus.OK, full.getStatusCode());
        assertEquals(0L, full.getHeaders().getContentLength());
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, full.getHeaders().getContentType());
        InputStreamResource body = assertInstanceOf(InputStreamResource.class, full.getBody());
        try (InputStream in = body.getInputStream()) {
            assertEquals(0, in.readAllBytes().length);
        }

        ResponseEntity<?> ranged = controller.content(1L, "bytes=0-10");
        assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, ranged.getStatusCode());
        assertEquals("bytes */0", ranged.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        verify(storageProvider, never()).getObject(anyString(), anyLong(), anyLong());
    }

    @Test
    void fallsBackToOfficeMimeTypeWhenHeadProbeIsTruncatedZip() {
        byte[] truncatedZipHead = new byte[4096];
        truncatedZipHead[0] = 'P';
        truncatedZipHead[1] = 'K';
        truncatedZipHead[2] = 0x03;
        truncatedZipHead[3] = 0x04;

        Material slide = material(MaterialType.SLIDE);
        when(materialService.requireOwned(1L, 1L)).thenReturn(slide);
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(1_000_000L);
        when(storageProvider.getObject(OBJECT_KEY, 0L, 4096L)).thenReturn(new ByteArrayInputStream(truncatedZipHead));
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(truncatedZipHead));

        ResponseEntity<?> slideResp = controller.content(1L, null);
        assertEquals(MediaType.valueOf(DocumentFormat.PPTX.contentType()), slideResp.getHeaders().getContentType());

        Material docx = material(MaterialType.ASSIGNMENT);
        docx.setTitle("homework.docx");
        when(materialService.requireOwned(1L, 1L)).thenReturn(docx);
        when(storageProvider.getObject(OBJECT_KEY, 0L, 4096L)).thenReturn(new ByteArrayInputStream(truncatedZipHead));
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(truncatedZipHead));

        ResponseEntity<?> docxResp = controller.content(1L, null);
        assertEquals(MediaType.valueOf(DocumentFormat.DOCX.contentType()), docxResp.getHeaders().getContentType());
    }

    @Test
    void accelModeReturnsXAccelRedirectWithoutReadingStream() throws Exception {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "ACCEL", "/_minio_internal/", 300);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.internalPath(OBJECT_KEY)).thenReturn("/sujistudy/materials/1/x");

        ResponseEntity<?> response = accelController.content(1L, "bytes=0-1023");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("/_minio_internal/sujistudy/materials/1/x",
                response.getHeaders().getFirst("X-Accel-Redirect"));
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
        assertEquals("private, no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        assertEquals(MediaType.valueOf("video/mp4"), response.getHeaders().getContentType());
        assertNull(response.getBody());
        verify(storageProvider, never()).objectSize(anyString());
        verify(storageProvider, never()).getObject(anyString());
        verify(storageProvider, never()).getObject(anyString(), anyLong(), anyLong());

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(accelController).build();
        mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.header()
                        .string("X-Accel-Redirect", "/_minio_internal/sujistudy/materials/1/x"))
                .andExpect(MockMvcResultMatchers.header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(MockMvcResultMatchers.header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(MockMvcResultMatchers.content().bytes(new byte[0]));
    }

    @Test
    void accelModeFallsBackToJvmWhenInternalPathIsNull() throws IOException {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal", 300);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.internalPath(OBJECT_KEY)).thenReturn(null);
        when(storageProvider.objectSize(OBJECT_KEY)).thenReturn(3L);
        byte[] payload = {7, 8, 9};
        when(storageProvider.getObject(OBJECT_KEY)).thenReturn(new ByteArrayInputStream(payload));

        ResponseEntity<?> response = accelController.content(1L, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNull(response.getHeaders().getFirst("X-Accel-Redirect"));
        InputStreamResource body = assertInstanceOf(InputStreamResource.class, response.getBody());
        try (InputStream in = body.getInputStream()) {
            assertArrayEquals(payload, in.readAllBytes());
        }
    }

    @Test
    void accelModeRejectsUnauthorizedWithoutLeakingObjectKey() throws Exception {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal", 300);
        when(materialService.requireOwned(99L, 1L))
                .thenThrow(new MaterialNotFoundException("材料不存在"));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(accelController).build();

        MvcResult result = mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/99/content"))
                .andExpect(MockMvcResultMatchers.status().isNotFound())
                .andExpect(MockMvcResultMatchers.header().doesNotExist("X-Accel-Redirect"))
                .andReturn();
        assertFalse(result.getResponse().getContentAsString().contains(OBJECT_KEY));
        verifyNoInteractions(storageProvider);
    }

    @Test
    void accelModeRejectsUnsafeCharactersAndPathTraversal() throws Exception {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal", 300);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(accelController).build();

        for (String unsafe : new String[]{
                "/sujistudy/materials/1/x\r\nSet-Cookie: bad=1",
                "/sujistudy/materials/1/x\n",
                "/sujistudy/materials/1/x\u0000",
                "/sujistudy/materials/../secret",
                "/sujistudy/materials\\1\\x"
        }) {
            when(storageProvider.internalPath(OBJECT_KEY)).thenReturn(unsafe);
            mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content"))
                    .andExpect(MockMvcResultMatchers.status().isBadRequest())
                    .andExpect(MockMvcResultMatchers.header().doesNotExist("X-Accel-Redirect"));
        }

        MaterialPreviewController badPrefixController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal/../evil", 300);
        when(storageProvider.internalPath(OBJECT_KEY)).thenReturn("/sujistudy/materials/1/x");
        assertThrows(IllegalArgumentException.class, () -> badPrefixController.content(1L, null));
    }

    @Test
    void accelModeForwardsPresignedQueryInXAccelRedirect() throws Exception {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal", 300);
        String signedTarget = "/sujistudy/materials/1/x?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=suji%2F2026%2Fus-east-1%2Fs3%2Faws4_request&X-Amz-Signature=sig123";
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.internalPresignedPath(OBJECT_KEY, Duration.ofSeconds(300))).thenReturn(signedTarget);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(accelController).build();
        mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.header()
                        .string("X-Accel-Redirect", "/_minio_internal" + signedTarget))
                .andExpect(MockMvcResultMatchers.header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"));
        verify(storageProvider, never()).objectSize(anyString());
        verify(storageProvider, never()).getObject(anyString());
    }

    @Test
    void accelModeRejectsEncodedTraversalAndFragmentOrQueryInjection() throws Exception {
        MaterialPreviewController accelController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "accel", "/_minio_internal", 300);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(accelController).build();

        for (String injected : new String[]{
                "/sujistudy/materials/%2e%2e/secret",
                "/sujistudy/materials/1/x#fragment",
                "/sujistudy/materials/1/x?",
                "/sujistudy/materials/1/x?X-Amz-Signature=ok#evil",
                "/sujistudy/materials/1/x?X-Amz-Signature=bad value",
                "/sujistudy/materials/1/x?X-Amz-Signature=bad\r\nHeader: 1"
        }) {
            when(storageProvider.internalPresignedPath(OBJECT_KEY, Duration.ofSeconds(300))).thenReturn(injected);
            mockMvc.perform(MockMvcRequestBuilders.get("/api/materials/1/content"))
                    .andExpect(MockMvcResultMatchers.status().isBadRequest())
                    .andExpect(MockMvcResultMatchers.header().doesNotExist("X-Accel-Redirect"));
        }

        for (String badPrefix : new String[]{
                "/_minio_internal/%2e%2e",
                "/_minio_internal?x=1",
                "/_minio_internal#frag"
        }) {
            MaterialPreviewController badPrefixController = new MaterialPreviewController(
                    materialService, materialBlockMapper, storageProvider,
                    "accel", badPrefix, 300);
            when(storageProvider.internalPresignedPath(OBJECT_KEY, Duration.ofSeconds(300)))
                    .thenReturn("/sujistudy/materials/1/x");
            assertThrows(IllegalArgumentException.class, () -> badPrefixController.content(1L, null));
        }
    }

    @Test
    void presignedModeReturnsFoundRedirectWithoutReadingStream() {
        MaterialPreviewController presignedController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "presigned", "/_minio_internal", 120);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.presignedGetUrl(OBJECT_KEY, Duration.ofSeconds(120)))
                .thenReturn("https://minio.example/sujistudy/materials/1/x?X-Amz-Signature=demo");

        ResponseEntity<?> response = presignedController.content(1L, null);

        assertEquals(HttpStatus.FOUND, response.getStatusCode());
        assertEquals("https://minio.example/sujistudy/materials/1/x?X-Amz-Signature=demo",
                response.getHeaders().getFirst(HttpHeaders.LOCATION));
        assertEquals("private, no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
        assertNull(response.getBody());
        verify(storageProvider, never()).objectSize(anyString());
        verify(storageProvider, never()).getObject(anyString());
        verify(storageProvider, never()).getObject(anyString(), anyLong(), anyLong());
    }

    @Test
    void presignedModeRejectsControlCharsInLocation() {
        MaterialPreviewController presignedController = new MaterialPreviewController(
                materialService, materialBlockMapper, storageProvider,
                "presigned", "/_minio_internal", 120);
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.VIDEO));
        when(storageProvider.presignedGetUrl(OBJECT_KEY, Duration.ofSeconds(120)))
                .thenReturn("https://minio.example/a\r\nLocation: https://evil.example");

        assertThrows(IllegalArgumentException.class, () -> presignedController.content(1L, null));
    }

    @Test
    void minioStorageProviderNormalizesAndValidatesInternalPath() throws Exception {
        MinioClient minioClient = mock(MinioClient.class);
        MinioStorageProvider slashBucketProvider = new MinioStorageProvider(minioClient, "/sujistudy/");
        assertEquals("/sujistudy/materials/1/x", slashBucketProvider.internalPath("materials//1/x"));

        MinioStorageProvider provider = new MinioStorageProvider(minioClient, "sujistudy");
        assertEquals("/sujistudy/materials/1/x", provider.internalPath("materials//1/x"));
        assertEquals("/sujistudy/materials/1/x", provider.internalPath("/materials/1/x"));
        assertNull(provider.internalPath("   "));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials/../secret"));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials/%2e%2e/secret"));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials/1?x=1"));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials/1#frag"));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials/1\nx"));
        assertThrows(IllegalArgumentException.class, () -> provider.internalPath("materials\\1\\x"));

        when(minioClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn("http://127.0.0.1:9000/sujistudy/materials/1/x?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=sig");
        assertEquals("/sujistudy/materials/1/x?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=sig",
                provider.internalPresignedPath("materials/1/x", Duration.ofSeconds(300)));
    }

    @Test
    void servesRenderedPageFromJsonMetadata() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(imageBlock(
                "{\"pageNo\":2,\"objectKey\":\"materials/1/pages/page-2.png\"}"));
        byte[] png = {1, 2, 3, 4};
        when(storageProvider.getObject("materials/1/pages/page-2.png"))
                .thenReturn(new ByteArrayInputStream(png));

        ResponseEntity<byte[]> response = controller.page(1L, 2);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertArrayEquals(png, response.getBody());
        verify(materialService).requireOwned(1L, 1L);
    }

    @Test
    void fallsBackToRelativeObjectKeyWhenBlockTextIsPlainPath() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(imageBlock("images/page_0_image_0.jpg"));
        byte[] png = {9, 8, 7};
        when(storageProvider.getObject("materials/1/images/page_0_image_0.jpg"))
                .thenReturn(new ByteArrayInputStream(png));

        ResponseEntity<byte[]> response = controller.page(1L, 1);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertArrayEquals(png, response.getBody());
        verify(storageProvider).getObject("materials/1/images/page_0_image_0.jpg");
    }

    @Test
    void normalizesBackslashAndLeadingSlashInPlainPath() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(imageBlock("\\images\\page_1.jpg"));
        when(storageProvider.getObject("materials/1/images/page_1.jpg"))
                .thenReturn(new ByteArrayInputStream(new byte[]{5}));

        assertEquals(HttpStatus.OK, controller.page(1L, 1).getStatusCode());
        verify(storageProvider).getObject("materials/1/images/page_1.jpg");
    }

    @Test
    void reportsMissingPageObjectWithPageNumberAndKey() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(imageBlock("images/missing.jpg"));
        when(storageProvider.getObject("materials/1/images/missing.jpg"))
                .thenThrow(new IllegalStateException("对象不存在"));

        MaterialNotFoundException exception =
                assertThrows(MaterialNotFoundException.class, () -> controller.page(1L, 3));

        assertEquals("页面图片缺失：第 3 页对象 materials/1/images/missing.jpg 无法读取", exception.getMessage());
    }

    @Test
    void rejectsPageWithoutImageBlock() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(null);

        MaterialNotFoundException exception =
                assertThrows(MaterialNotFoundException.class, () -> controller.page(1L, 4));

        assertEquals("页面未渲染：第 4 页没有图片块", exception.getMessage());
    }

    @Test
    void rejectsTraversalInsidePlainImagePath() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        when(materialBlockMapper.selectOne(any())).thenReturn(imageBlock("../secret.png"));

        assertThrows(MaterialNotFoundException.class, () -> controller.page(1L, 1));
        verify(storageProvider, never()).getObject(anyString());
    }

    @Test
    void pageTextReturnsNonImageBlocksInIndexOrder() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        MaterialBlock title = textBlock("TITLE", 0, "第一章 绪论");
        MaterialBlock paragraph = textBlock("PARAGRAPH", 1, "正文内容");
        when(materialBlockMapper.selectList(any())).thenReturn(java.util.List.of(title, paragraph));

        MaterialPreviewController.PageText pageText = controller.pageText(1L, 2);

        assertEquals(1L, pageText.materialId());
        assertEquals(2, pageText.pageNo());
        assertEquals(2, pageText.blocks().size());
        assertEquals("TITLE", pageText.blocks().get(0).type());
        assertEquals("第一章 绪论", pageText.blocks().get(0).text());
        assertEquals("PARAGRAPH", pageText.blocks().get(1).type());
        verify(materialService).requireOwned(1L, 1L);
    }

    @Test
    void pageTextTruncatesEachBlockTo4000CodePointsAndSkipsBlankText() {
        when(materialService.requireOwned(1L, 1L)).thenReturn(material(MaterialType.LECTURE_PDF));
        MaterialBlock longBlock = textBlock("PARAGRAPH", 0, "😀".repeat(4001));
        MaterialBlock blankBlock = textBlock("PARAGRAPH", 1, "   ");
        when(materialBlockMapper.selectList(any())).thenReturn(java.util.List.of(longBlock, blankBlock));

        MaterialPreviewController.PageText pageText = controller.pageText(1L, 1);

        assertEquals(1, pageText.blocks().size());
        assertEquals("😀".repeat(4000), pageText.blocks().get(0).text());
    }

    @Test
    void pageTextRequiresOwnership() {
        when(materialService.requireOwned(9L, 1L)).thenThrow(new MaterialNotFoundException("材料不存在"));

        assertThrows(MaterialNotFoundException.class, () -> controller.pageText(9L, 1));
        verifyNoInteractions(materialBlockMapper);
    }

    private MaterialBlock imageBlock(String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(1L);
        block.setBlockType("IMAGE");
        block.setPageNo(1);
        block.setText(text);
        return block;
    }

    private MaterialBlock textBlock(String type, int index, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(1L);
        block.setBlockType(type);
        block.setPageNo(1);
        block.setBlockIndex(index);
        block.setText(text);
        return block;
    }

    private Material material(MaterialType type) {
        Material material = new Material();
        material.setId(1L);
        material.setUserId(1L);
        material.setMaterialType(type);
        material.setObjectKey(OBJECT_KEY);
        return material;
    }
}
