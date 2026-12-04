package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.ilearn.CaptchaImage;
import com.sujistudy.ilearn.IlearnCourse;
import com.sujistudy.ilearn.IlearnImportJob;
import com.sujistudy.ilearn.IlearnImportJobNotFoundException;
import com.sujistudy.ilearn.IlearnRecord;
import com.sujistudy.ilearn.IlearnService;
import com.sujistudy.ilearn.IlearnSessionExpiredException;
import com.sujistudy.ilearn.IlearnSessionView;
import com.sujistudy.ilearn.IlearnTerm;
import com.sujistudy.ilearn.ImportLectureResult;
import com.sujistudy.ilearn.LoginResult;
import com.sujistudy.ilearn.QrLoginPollResult;
import com.sujistudy.ilearn.QrLoginStartResult;
import com.sujistudy.ilearn.WechatCodeResult;
import com.sujistudy.model.MaterialType;
import com.sujistudy.videoimport.VideoImportException;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class IlearnControllerTest {

    private static final long USER_ID = 7L;

    @Mock
    private IlearnService ilearnService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(USER_ID);
        mockMvc = MockMvcBuilders.standaloneSetup(new IlearnController(ilearnService)).build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void returnsSessionStatusInLocalMode() throws Exception {
        when(ilearnService.getSession(USER_ID))
                .thenReturn(new IlearnSessionView(true, "张三", "20210001", "计算机学院", "2026-12-02T10:00:00"));

        mockMvc.perform(get("/api/ilearn/session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connected").value(true))
                .andExpect(jsonPath("$.studentName").value("张三"))
                .andExpect(jsonPath("$.studentNo").value("20210001"));
    }

    @Test
    void returns404InCloudMode() throws Exception {
        when(ilearnService.getSession(USER_ID))
                .thenThrow(new VideoImportUnsupportedException("仅本地版支持学在吉大导入"));

        mockMvc.perform(get("/api/ilearn/session"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("仅本地版支持学在吉大导入"));
    }

    @Test
    void returns409WithBusinessCodeWhenSessionExpired() throws Exception {
        when(ilearnService.listTerms(USER_ID))
                .thenThrow(new IlearnSessionExpiredException("学在吉大会话已过期，请重新登录"));

        mockMvc.perform(get("/api/ilearn/terms"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILEARN_SESSION_EXPIRED"))
                .andExpect(jsonPath("$.error").value("学在吉大会话已过期，请重新登录"));
    }

    @Test
    void loginWechatCodeAndVerifyRoutesDelegateToService() throws Exception {
        when(ilearnService.login(USER_ID, "20210001", "secret"))
                .thenReturn(new LoginResult("NEED_WECHAT_CODE", "需要二次认证", null));
        when(ilearnService.fetchCaptcha(USER_ID))
                .thenReturn(new CaptchaImage(new byte[]{1, 2, 3}, "image/png"));
        when(ilearnService.requestWechatCode(USER_ID, "ABCD"))
                .thenReturn(new WechatCodeResult("SUCCESS", "已发送"));
        when(ilearnService.verifyWechatLogin(USER_ID, "ABCD", "123456"))
                .thenReturn(new LoginResult("SUCCESS", "登录成功",
                        new IlearnSessionView(true, "张三", "20210001", "计算机学院", "2026-12-02T10:00:00")));

        mockMvc.perform(post("/api/ilearn/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"20210001","password":"secret"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEED_WECHAT_CODE"));

        mockMvc.perform(get("/api/ilearn/captcha"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(content().bytes(new byte[]{1, 2, 3}));

        mockMvc.perform(post("/api/ilearn/wechat-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"imageCaptcha":"ABCD"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        mockMvc.perform(post("/api/ilearn/login/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"imageCaptcha":"ABCD","wechatCode":"123456"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.session.connected").value(true));
    }

    @Test
    void logoutReturnsNoContent() throws Exception {
        mockMvc.perform(delete("/api/ilearn/session"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        verify(ilearnService).logout(USER_ID);
    }

    @Test
    void listsTermsCoursesRecordsAndImportsVideoWith201() throws Exception {
        when(ilearnService.listTerms(USER_ID))
                .thenReturn(List.of(new IlearnTerm("t1", "2025-2026", "2", "春", "2025-2026 春季学期", true)));
        when(ilearnService.listCourses(USER_ID, "2025-2026", "2"))
                .thenReturn(List.of(new IlearnCourse("c1", "cls-1", "course-1", "高等数学", "李老师", "t1", "周一1-2节", "数学学院")));
        when(ilearnService.listRecords(USER_ID, "t1", "cls-1"))
                .thenReturn(List.of(new IlearnRecord("r1", "res-1", "第一讲", "李老师", "高等数学", "2026-03-01", "1", "1-2节", "45:00", "逸夫楼101")));

        Material material = new Material();
        material.setId(99L);
        material.setMaterialType(MaterialType.VIDEO);
        material.setTitle("第一讲");
        material.setStatus("PROCESSING");
        when(ilearnService.importLectureVideo(USER_ID, "res-1", "第一讲", "HDMI", false))
                .thenReturn(new ImportLectureResult(material, false, "HDMI"));

        mockMvc.perform(get("/api/ilearn/terms"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("t1"))
                .andExpect(jsonPath("$[0].selected").value(true));

        mockMvc.perform(get("/api/ilearn/courses").param("year", "2025-2026").param("term", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].classId").value("cls-1"));

        mockMvc.perform(get("/api/ilearn/courses/cls-1/records").param("termId", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].resourceId").value("res-1"));

        mockMvc.perform(post("/api/ilearn/import-video")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"resourceId":"res-1","title":"第一讲","perspective":"HDMI","usePlatformSubtitle":false}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.material.id").value(99))
                .andExpect(jsonPath("$.subtitleImported").value(false))
                .andExpect(jsonPath("$.perspective").value("HDMI"));
    }

    @Test
    void startImportReturns202WithJobIdAndQueryReturnsView() throws Exception {
        when(ilearnService.startImportJob(USER_ID, "res-1", "第一讲", "HDMI", true)).thenReturn("job-abc");
        when(ilearnService.getImportJob(USER_ID, "job-abc")).thenReturn(new IlearnImportJob.ImportJobView(
                "job-abc", "DOWNLOADING", 1024L, 4096L, 512L, "正在下载录播视频", null, null));

        mockMvc.perform(post("/api/ilearn/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"resourceId":"res-1","title":"第一讲","perspective":"HDMI"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value("job-abc"));

        mockMvc.perform(get("/api/ilearn/import/jobs/job-abc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value("job-abc"))
                .andExpect(jsonPath("$.status").value("DOWNLOADING"))
                .andExpect(jsonPath("$.bytesDone").value(1024))
                .andExpect(jsonPath("$.bytesTotal").value(4096))
                .andExpect(jsonPath("$.speedBytesPerSec").value(512))
                .andExpect(jsonPath("$.message").value("正在下载录播视频"))
                .andExpect(jsonPath("$.errorCode").doesNotExist())
                .andExpect(jsonPath("$.result").doesNotExist());
    }

    @Test
    void startImportDefaultsSubtitleToEnabledAndForwardsNullPerspective() throws Exception {
        when(ilearnService.startImportJob(USER_ID, "res-1", null, null, true)).thenReturn("job-1");

        mockMvc.perform(post("/api/ilearn/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"resourceId":"res-1"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value("job-1"));

        verify(ilearnService).startImportJob(USER_ID, "res-1", null, null, true);
    }

    @Test
    void startImportPassesExplicitPerspectiveAndSubtitleFlag() throws Exception {
        when(ilearnService.startImportJob(USER_ID, "res-2", null, "TEACHER", false)).thenReturn("job-2");

        mockMvc.perform(post("/api/ilearn/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"resourceId":"res-2","perspective":"TEACHER","usePlatformSubtitle":false}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value("job-2"));

        verify(ilearnService).startImportJob(USER_ID, "res-2", null, "TEACHER", false);
    }

    @Test
    void queryingAnotherUsersImportJobReturns404() throws Exception {
        when(ilearnService.getImportJob(USER_ID, "foreign-job"))
                .thenThrow(new IlearnImportJobNotFoundException("导入任务不存在或已过期"));

        mockMvc.perform(get("/api/ilearn/import/jobs/foreign-job"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("导入任务不存在或已过期"));
    }

    @Test
    void importJobViewExposesFinishedResultAndErrorCode() throws Exception {
        when(ilearnService.getImportJob(USER_ID, "job-done")).thenReturn(new IlearnImportJob.ImportJobView(
                "job-done", "DONE", 4096L, 4096L, 2048L, "导入完成",
                new IlearnImportJob.ImportResultView(99L, true, "HDMI"), null));
        when(ilearnService.getImportJob(USER_ID, "job-failed")).thenReturn(new IlearnImportJob.ImportJobView(
                "job-failed", "FAILED", 0L, 0L, 0L, "学在吉大会话已过期，请重新登录", null, "ILEARN_SESSION_EXPIRED"));

        mockMvc.perform(get("/api/ilearn/import/jobs/job-done"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.result.materialId").value(99))
                .andExpect(jsonPath("$.result.subtitleImported").value(true))
                .andExpect(jsonPath("$.result.perspective").value("HDMI"));

        mockMvc.perform(get("/api/ilearn/import/jobs/job-failed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.errorCode").value("ILEARN_SESSION_EXPIRED"))
                .andExpect(jsonPath("$.result").doesNotExist());
    }

    @Test
    void mapsImportAndArgumentErrorsTo400() throws Exception {
        when(ilearnService.importLectureVideo(USER_ID, "res-bad", null, "HDMI", true))
                .thenThrow(new VideoImportException("下载地址指向内网或保留地址，已拒绝访问"));

        mockMvc.perform(post("/api/ilearn/import-video")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"resourceId":"res-bad","perspective":"HDMI"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("下载地址指向内网或保留地址，已拒绝访问"));
    }

    @Test
    void startQrLoginDelegatesToServiceAndReturnsPayload() throws Exception {
        when(ilearnService.startQrLogin(USER_ID))
                .thenReturn(new QrLoginStartResult(
                        "qr-uuid-1",
                        "https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-uuid-1&service=https%3A%2F%2Fjwcidentity.jlu.edu.cn",
                        180));

        mockMvc.perform(post("/api/ilearn/qr-login/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uuid").value("qr-uuid-1"))
                .andExpect(jsonPath("$.qrUrl").value(
                        "https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-uuid-1&service=https%3A%2F%2Fjwcidentity.jlu.edu.cn"))
                .andExpect(jsonPath("$.expiresInSeconds").value(180));
    }

    @Test
    void pollQrLoginReturnsNoStoreHeaderAndResultPayload() throws Exception {
        when(ilearnService.pollQrLogin(USER_ID, "qr-uuid-1"))
                .thenReturn(new QrLoginPollResult("PENDING", "等待使用智慧吉大扫码", null));
        when(ilearnService.pollQrLogin(USER_ID, "qr-uuid-2"))
                .thenReturn(new QrLoginPollResult("SUCCESS", "登录成功",
                        new IlearnSessionView(true, "李四", "20220009", "软件学院", "2026-12-02T12:00:00")));

        mockMvc.perform(get("/api/ilearn/qr-login/qr-uuid-1"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.message").value("等待使用智慧吉大扫码"))
                .andExpect(jsonPath("$.session").doesNotExist());

        mockMvc.perform(get("/api/ilearn/qr-login/qr-uuid-2"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.session.connected").value(true))
                .andExpect(jsonPath("$.session.studentName").value("李四"));
    }

    @Test
    void qrLoginRoutesReturn404InCloudMode() throws Exception {
        when(ilearnService.startQrLogin(USER_ID))
                .thenThrow(new VideoImportUnsupportedException("仅本地版支持学在吉大导入"));
        when(ilearnService.pollQrLogin(USER_ID, "qr-uuid-1"))
                .thenThrow(new VideoImportUnsupportedException("仅本地版支持学在吉大导入"));

        mockMvc.perform(post("/api/ilearn/qr-login/start"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("仅本地版支持学在吉大导入"));

        mockMvc.perform(get("/api/ilearn/qr-login/qr-uuid-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("仅本地版支持学在吉大导入"));
    }
}
