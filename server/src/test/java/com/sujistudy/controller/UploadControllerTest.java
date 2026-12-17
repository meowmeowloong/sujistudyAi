package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PreprocessProducer;
import com.sujistudy.service.UploadFingerprintConflictException;
import com.sujistudy.service.UploadPresignUnsupportedException;
import com.sujistudy.service.UploadService;
import com.sujistudy.service.UploadService.PresignedPart;
import com.sujistudy.service.UploadService.PresignedParts;
import com.sujistudy.storage.StorageProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class UploadControllerTest {

    @Mock
    private UploadService uploadService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
        mockMvc = MockMvcBuilders.standaloneSetup(new UploadController(uploadService)).build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void returnsCreatedUploadSession() throws Exception {
        UploadSession session = new UploadSession();
        session.setUploadId("upload-1");
        session.setTotalParts(2);
        when(uploadService.createSession(1L, 2, 7L)).thenReturn(session);

        mockMvc.perform(post("/api/uploads/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"materialId":1,"totalParts":2}
                                """))
                .andExpect(status().isCreated())
                .andExpect(content().json("""
                        {"uploadId":"upload-1","totalParts":2}
                        """, true));
    }

    @Test
    void returnsOnlyTheCurrentUsersActiveUploadSummaries() throws Exception {
        var active = new UploadService.ActiveUpload("upload-1", 1L, "课程笔记", MaterialType.LECTURE_PDF,
                3, 2, List.of(1, 3), LocalDateTime.of(2026, 12, 3, 10, 0));
        when(uploadService.listActiveUploads(7L)).thenReturn(List.of(active));

        mockMvc.perform(get("/api/uploads/active"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].uploadId").value("upload-1"))
                .andExpect(jsonPath("$[0].materialId").value(1))
                .andExpect(jsonPath("$[0].materialTitle").value("课程笔记"))
                .andExpect(jsonPath("$[0].materialType").value("LECTURE_PDF"))
                .andExpect(jsonPath("$[0].totalParts").value(3))
                .andExpect(jsonPath("$[0].doneParts").value(2))
                .andExpect(jsonPath("$[0].uploadedParts[0]").value(1))
                .andExpect(jsonPath("$[0].uploadedParts[1]").value(3))
                .andExpect(jsonPath("$[0].createdAt").exists());
    }

    @Test
    void returnsTheExactStoredPartNumbersForResume() throws Exception {
        when(uploadService.status("upload-1", 7L)).thenReturn(
                new UploadService.UploadStatus("upload-1", 1L, 4, 2, "INIT", List.of(2, 4)));

        mockMvc.perform(get("/api/uploads/upload-1"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"uploadId":"upload-1","materialId":1,"totalParts":4,"doneParts":2,
                         "status":"INIT","uploadedParts":[2,4]}
                        """, true));
    }

    @Test
    void returnsBadRequestWhenPartNumberIsOutOfRange() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "part.bin", MediaType.APPLICATION_OCTET_STREAM_VALUE, new byte[]{1});
        doThrow(new IllegalArgumentException("分片号必须在 1 到 2 之间"))
                .when(uploadService).uploadPart(eq("upload-1"), eq(3), any(InputStream.class),
                        eq(file.getSize()), eq(file.getContentType()), eq(7L));

        mockMvc.perform(multipart(HttpMethod.PUT, "/api/uploads/{uploadId}/parts/{partNo}", "upload-1", 3)
                        .file(file))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("""
                        {"error":"分片号必须在 1 到 2 之间"}
                        """, true));
    }

    @Test
    void foreignMaterialCannotReadOrModifyUploadSession() throws Exception {
        var materials = mock(MaterialMapper.class);
        var sessions = mock(UploadSessionMapper.class);
        var storage = mock(StorageProvider.class);
        var service = new UploadService(materials, new MaterialService(materials), sessions, storage,
                mock(PreprocessProducer.class), mock(MaterialBlockMapper.class), mock(QuestionMapper.class),
                mock(VideoSegmentMapper.class), mock(VideoFrameMapper.class), mock(VideoSummaryMapper.class),
                mock(PlatformTransactionManager.class));
        var mvc = MockMvcBuilders.standaloneSetup(new UploadController(service)).build();

        Material foreign = new Material();
        foreign.setUserId(8L);
        when(materials.selectById(1L)).thenReturn(foreign);
        UploadSession session = new UploadSession();
        session.setMaterialId(1L);
        session.setUploadId("upload-1");
        when(sessions.selectOne(any())).thenReturn(session);

        var missing = content().json("""
                {"error":"材料不存在"}
                """, true);
        mvc.perform(post("/api/uploads/init")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"materialId\":1,\"totalParts\":2}"))
                .andExpect(status().isBadRequest()).andExpect(missing);
        mvc.perform(get("/api/uploads/upload-1"))
                .andExpect(status().isBadRequest()).andExpect(missing);
        mvc.perform(post("/api/uploads/upload-1/complete"))
                .andExpect(status().isBadRequest()).andExpect(missing);
        mvc.perform(multipart(HttpMethod.PUT, "/api/uploads/upload-1/parts/1")
                        .file(new MockMultipartFile("file", new byte[]{1})))
                .andExpect(status().isBadRequest()).andExpect(missing);
        verifyNoInteractions(storage);
    }

    @Test
    void returnsBadRequestWhenCreateSessionExceedsLimits() throws Exception {
        when(uploadService.createSession(1L, 1001, 7L))
                .thenThrow(new IllegalArgumentException("单次上传分片数不能超过 1000"));

        mockMvc.perform(post("/api/uploads/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"materialId\":1,\"totalParts\":1001}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("""
                        {"error":"单次上传分片数不能超过 1000"}
                        """, true));
    }

    @Test
    void initializesUploadWithFileFingerprintAndSize() throws Exception {
        UploadSession session = new UploadSession();
        session.setUploadId("upload-1");
        session.setTotalParts(2);
        when(uploadService.createSession(1L, 2, 7L, "hash-a", 1024L)).thenReturn(session);

        mockMvc.perform(post("/api/uploads/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"materialId":1,"totalParts":2,"fileHash":"hash-a","fileSize":1024}
                                """))
                .andExpect(status().isCreated())
                .andExpect(content().json("""
                        {"uploadId":"upload-1","totalParts":2}
                        """, true));

        org.mockito.Mockito.verify(uploadService).createSession(1L, 2, 7L, "hash-a", 1024L);
    }

    @Test
    void returnsPresignedPartUrl() throws Exception {
        when(uploadService.presignPart("upload-1", 2, "hash-a", 1024L, 100L, 7L))
                .thenReturn(new PresignedPart("https://files.example.com/bucket/uploads/upload-1/part-2?sig=1",
                        300, 2));

        mockMvc.perform(post("/api/uploads/upload-1/parts/2/presign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileHash":"hash-a","fileSize":1024,"partSize":100}
                                """))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"url":"https://files.example.com/bucket/uploads/upload-1/part-2?sig=1",
                         "expiresInSeconds":300,"partNo":2}
                        """, true));
    }

    @Test
    void acceptsPresignRequestWithoutFingerprintOrBody() throws Exception {
        when(uploadService.presignPart("upload-1", 1, null, null, null, 7L))
                .thenReturn(new PresignedPart("https://files.example.com/part-1", 300, 1));

        mockMvc.perform(post("/api/uploads/upload-1/parts/1/presign"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partNo").value(1));
    }

    @Test
    void returnsConflictWhenResumeFingerprintMismatches() throws Exception {
        when(uploadService.presignPart("upload-1", 1, "wrong", 1024L, 100L, 7L))
                .thenThrow(new UploadFingerprintConflictException(
                        "文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。"));

        mockMvc.perform(post("/api/uploads/upload-1/parts/1/presign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileHash":"wrong","fileSize":1024,"partSize":100}
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().json("""
                        {"error":"文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。",
                         "code":"UPLOAD_FINGERPRINT_MISMATCH"}
                        """, true));
    }

    @Test
    void returnsNotImplementedWhenPresignIsDisabled() throws Exception {
        when(uploadService.presignPart("upload-1", 1, "hash-a", 1024L, 100L, 7L))
                .thenThrow(new UploadPresignUnsupportedException("未开启 MinIO 预签名直传"));

        mockMvc.perform(post("/api/uploads/upload-1/parts/1/presign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileHash":"hash-a","fileSize":1024,"partSize":100}
                                """))
                .andExpect(status().isNotImplemented())
                .andExpect(content().json("""
                        {"error":"未开启 MinIO 预签名直传","code":"UPLOAD_PRESIGN_UNSUPPORTED"}
                        """, true));
    }

    @Test
    void returnsBatchPresignedPartUrls() throws Exception {
        when(uploadService.presignParts("upload-1", List.of(1, 2), "hash-a", 1024L, 100L, 7L))
                .thenReturn(new PresignedParts(300, List.of(
                        new PresignedPart("https://files.example.com/part-1", 300, 1),
                        new PresignedPart("https://files.example.com/part-2", 300, 2))));

        mockMvc.perform(post("/api/uploads/upload-1/parts/presign")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"partNos":[1,2],"fileHash":"hash-a","fileSize":1024,"partSize":100}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiresInSeconds").value(300))
                .andExpect(jsonPath("$.parts[0].partNo").value(1))
                .andExpect(jsonPath("$.parts[1].url").value("https://files.example.com/part-2"));
    }
}
