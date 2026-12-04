package com.sujistudy.ilearn;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.asr.AsrSegment;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.IlearnSession;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.IlearnSessionMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PreprocessMessage;
import com.sujistudy.service.PreprocessProducer;
import com.sujistudy.service.VideoTranscriptionService;
import com.sujistudy.storage.StorageProvider;
import com.sujistudy.videoimport.VideoImportException;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IlearnServiceTest {

    private static final long USER_ID = 7L;
    private static final String TEST_SECRET = "sujistudy-test-secret-key-for-ilearn-unit-tests";

    private final AuthConfigService authConfigService = mock(AuthConfigService.class);
    private final IlearnSessionMapper sessionMapper = mock(IlearnSessionMapper.class);
    private final MaterialService materialService = mock(MaterialService.class);
    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final VideoTranscriptionService videoTranscriptionService = mock(VideoTranscriptionService.class);
    private final PreprocessProducer preprocessProducer = mock(PreprocessProducer.class);
    private final HttpClient httpClient = mock(HttpClient.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<Long, IlearnSession> dbSessions = new ConcurrentHashMap<>();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-02T03:00:00Z"));
    private final InetAddress publicIp = ipv4(93, 184, 216, 34);

    private IlearnSessionStore sessionStore;
    private IlearnService service;

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, IlearnSession.class);

        when(authConfigService.config()).thenReturn(new AuthConfigService.Config(
                "local", "open", List.of("jlu.edu.cn"), true));

        when(sessionMapper.upsert(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            IlearnSession row = new IlearnSession();
            row.setUserId(invocation.getArgument(0));
            row.setStudentName(invocation.getArgument(1));
            row.setStudentNo(invocation.getArgument(2));
            row.setSchoolName(invocation.getArgument(3));
            row.setCookiesCipher(invocation.getArgument(4));
            row.setUpdatedAt(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
            dbSessions.put(row.getUserId(), row);
            return 1;
        });
        when(sessionMapper.selectById(any())).thenAnswer(invocation -> dbSessions.get(invocation.getArgument(0)));
        when(sessionMapper.deleteById(any(Long.class))).thenAnswer(invocation ->
                dbSessions.remove(invocation.getArgument(0)) == null ? 0 : 1);

        sessionStore = new IlearnSessionStore(sessionMapper, objectMapper, TEST_SECRET);
        service = buildService(host -> new InetAddress[]{publicIp});
    }

    @Test
    void cloudModeRejectsAllOperationsBeforeNetworkOrDbAccess() {
        when(authConfigService.config()).thenReturn(new AuthConfigService.Config(
                "cloud", "jlu-email", List.of("jlu.edu.cn"), true));

        assertThatThrownBy(() -> service.getSession(USER_ID)).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.login(USER_ID, "u", "p")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.fetchCaptcha(USER_ID)).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.requestWechatCode(USER_ID, "1234")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.verifyWechatLogin(USER_ID, "1234", "5678")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.startQrLogin(USER_ID)).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.pollQrLogin(USER_ID, "qr-uuid")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.logout(USER_ID)).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.listTerms(USER_ID)).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.listCourses(USER_ID, "2025-2026", "2")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.listRecords(USER_ID, "t1", "c1")).isInstanceOf(VideoImportUnsupportedException.class);
        assertThatThrownBy(() -> service.importLectureVideo(USER_ID, "r1", "t", "HDMI", true))
                .isInstanceOf(VideoImportUnsupportedException.class);

        verifyNoInteractions(httpClient, sessionMapper, materialService, storageProvider, preprocessProducer);
    }

    @Test
    void directLoginPersistsEncryptedCookiesAndRecoversAfterRestart() throws Exception {
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=cas-init; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                        "<form><input type=\"hidden\" name=\"lt\" value=\"LT-100-cas\"/>"
                                + "<input name=\"execution\" value=\"e1s1\"/></form>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<form><input id=\"username\" value=\"jlu_student\"/><input id=\"password\" value=\"transit_pwd\"/></form>");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login") && url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(),
                        "jsonpcallback({\"lt\":\"LT-200-ilearn\",\"execution\":\"e2s1\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login") && url.contains("isajax=true")) {
                String expectedB64 = Base64.getEncoder().encodeToString("transit_pwd".getBytes(StandardCharsets.UTF_8));
                assertThat(url).contains("password=" + java.net.URLEncoder.encode(expectedB64, StandardCharsets.UTF_8));
                return textResponse(200, request.uri(), Map.of(),
                        "logincallback({\"login\":\"success\",\"ticket\":\"ST-999-ticket\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=ilearn-secret-cookie; Path=/; Domain=.jlu.edu.cn")),
                        "ok");
            }
            if (url.startsWith(IlearnClient.ILEARNTEC + "/coursecenter/main/index")
                    || url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(200, request.uri(), Map.of(), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("SESSION=ilearn-secret-cookie");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"李明\",\"studyNo\":\"20220001\",\"schoolName\":\"软件学院\"}}");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        LoginResult result = service.login(USER_ID, "20220001", "MySuperSecretPwd");

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.session()).isNotNull();
        assertThat(result.session().connected()).isTrue();
        assertThat(result.session().studentName()).isEqualTo("李明");
        assertThat(result.session().studentNo()).isEqualTo("20220001");
        assertThat(result.session().schoolName()).isEqualTo("软件学院");

        IlearnSession persisted = dbSessions.get(USER_ID);
        assertThat(persisted).isNotNull();
        assertThat(persisted.getCookiesCipher())
                .doesNotContain("MySuperSecretPwd")
                .doesNotContain("ilearn-secret-cookie");

        // 模拟重启后端：重新构建 Service 后自动恢复加密会话。
        IlearnService restartedService = buildService(host -> new InetAddress[]{publicIp});
        IlearnSessionView restored = restartedService.getSession(USER_ID);
        assertThat(restored.connected()).isTrue();
        assertThat(restored.studentName()).isEqualTo("李明");
        assertThat(restored.studentNo()).isEqualTo("20220001");
    }

    @Test
    void secretKeyChangeCleansCorruptedRowAndReturnsDisconnected() {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpCookie cookie = new HttpCookie("SESSION", "abc");
        cookie.setDomain(".jlu.edu.cn");
        cookie.setPath("/");
        cm.getCookieStore().add(URI.create("https://jlu.edu.cn/"), cookie);
        sessionStore.save(USER_ID, new IlearnSessionStore.StudentInfo("李明", "20220001", "软件学院"), cm);

        IlearnSessionStore rotatedStore = new IlearnSessionStore(sessionMapper, objectMapper, "another-secret-key");
        IlearnClient client = new IlearnClient(httpClient, host -> new InetAddress[]{publicIp}, objectMapper, clock);
        IlearnService rotatedService = new IlearnService(authConfigService, rotatedStore, client,
                materialService, materialMapper, storageProvider, videoTranscriptionService, preprocessProducer, clock);

        IlearnSessionView view = rotatedService.getSession(USER_ID);
        assertThat(view.connected()).isFalse();
        assertThat(dbSessions).doesNotContainKey(USER_ID);
    }

    @Test
    void wrongPasswordReturnsWrongPasswordResult() throws Exception {
        stubHttp(new ArrayList<>(), request -> {
            if ("GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-1\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            return textResponse(200, request.uri(), Map.of(), "<div>用户名或密码错误</div>");
        });

        LoginResult result = service.login(USER_ID, "20220001", "wrong");

        assertThat(result.status()).isEqualTo("WRONG_PASSWORD");
        assertThat(result.session()).isNull();
        assertThat(dbSessions).isEmpty();
    }

    @Test
    void wechatTwoFactorFullFlowSucceedsAndClearsChallenge() throws Exception {
        List<HttpRequest> recorded = new ArrayList<>();
        AtomicReference<String> recheckStatus = new AtomicReference<>("img_code_error");

        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=cas-2fa; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                        "<input name=\"lt\" value=\"LT-2FA-1\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                if (recorded.stream().filter(r -> "POST".equals(r.method())).count() == 1) {
                    return textResponse(200, request.uri(), Map.of(),
                            "<form id=\"recheck\"><input name=\"WxCode\"/><input name=\"lt\" value=\"LT-2FA-2\"/>"
                                    + "<input name=\"execution\" value=\"e1s2\"/><input name=\"_eventId\" value=\"submit\"/></form>");
                }
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://jwcidentity.jlu.edu.cn/iplat-pass-jlu/thirdLogin/jlu/login?ticket=CAS-OK")),
                        "");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/code?")) {
                return bytesResponse(200, request.uri(), Map.of("content-type", List.of("image/png")), new byte[]{9, 8, 7});
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/recheckcode?")) {
                assertThat(request.headers().firstValue("X-Requested-With")).contains("XMLHttpRequest");
                assertThat(request.headers().firstValue("Referer").orElse("")).contains("/tpass/login");
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("recheck_djsendtime=");
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("recheck_mobile_error_info=" + recheckStatus.get() + "; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                        "");
            }
            if (url.startsWith("https://jwcidentity.jlu.edu.cn/")) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"stu2fa\"/><input id=\"password\" value=\"pwd2fa\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-I\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-2FA\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=cookie-2fa; Path=/; Domain=.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"王芳\",\"studyNo\":\"20220002\",\"schoolName\":\"计算机学院\"}}");
            }
            return textResponse(200, request.uri(), Map.of(), "ok");
        });

        LoginResult firstStep = service.login(USER_ID, "20220002", "pwd");
        assertThat(firstStep.status()).isEqualTo("NEED_WECHAT_CODE");

        CaptchaImage captcha = service.fetchCaptcha(USER_ID);
        assertThat(captcha.bytes()).containsExactly(9, 8, 7);
        assertThat(captcha.contentType()).isEqualTo("image/png");

        assertThat(service.requestWechatCode(USER_ID, "BAD1").status()).isEqualTo("CAPTCHA_ERROR");
        recheckStatus.set("get_times_more");
        assertThat(service.requestWechatCode(USER_ID, "OK12").status()).isEqualTo("TOO_FREQUENT");
        recheckStatus.set("success");
        assertThat(service.requestWechatCode(USER_ID, "OK12").status()).isEqualTo("SUCCESS");

        LoginResult verified = service.verifyWechatLogin(USER_ID, "OK12", "654321");
        assertThat(verified.status()).isEqualTo("SUCCESS");
        assertThat(verified.session().studentName()).isEqualTo("王芳");

        // 验证完成后挑战立即清除。
        assertThatThrownBy(() -> service.fetchCaptcha(USER_ID))
                .isInstanceOf(IlearnSessionExpiredException.class);
    }

    @Test
    void pendingChallengeExpiresAfterTenMinutes() throws Exception {
        stubHttp(new ArrayList<>(), request -> {
            if ("GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-1\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            return textResponse(200, request.uri(), Map.of(),
                    "<form><input name=\"WxCode\"/><input name=\"lt\" value=\"LT-2\"/></form>");
        });

        assertThat(service.login(USER_ID, "20220002", "pwd").status()).isEqualTo("NEED_WECHAT_CODE");
        clock.advance(Duration.ofMinutes(11));

        assertThatThrownBy(() -> service.fetchCaptcha(USER_ID)).isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(service.requestWechatCode(USER_ID, "ABCD").status()).isEqualTo("SESSION_EXPIRED");
        assertThat(service.verifyWechatLogin(USER_ID, "ABCD", "123456").status()).isEqualTo("SESSION_EXPIRED");
    }

    @Test
    void listsTermsCoursesRecordsAndClearsSessionWhenUpstreamRedirectsToCas() throws Exception {
        seedPersistedSession();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.endsWith("/termList")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"t-2026\",\"year\":\"2025-2026\",\"num\":\"2\",\"name\":\"春季\",\"label\":\"2025-2026 春季学期\",\"selected\":true}]}}");
            }
            if (url.contains("/myClassroom?termYear=2025-2026&term=2")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"1\",\"classId\":\"cls-100\",\"courseId\":\"c-1\",\"courseName\":\"操作系统\",\"teacherName\":\"张教授\",\"termId\":\"t-2026\",\"weekTime\":\"周二 3-4节\",\"schoolName\":\"计算机学院\"}]}}");
            }
            if (url.contains("/getLiveAndRecordInfoList") && url.contains("termId=t-2026") && url.contains("teachClassId=cls-100")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"rec-1\",\"resourceId\":\"res-88\",\"title\":\"进程调度\",\"teacherName\":\"张教授\",\"courseName\":\"操作系统\",\"currentDate\":\"2026-04-02\",\"currentWeek\":\"6\",\"timeRange\":\"3-4节\",\"videoTimes\":\"48:12\",\"roomName\":\"敬信A301\"}]}}");
            }
            return textResponse(302, request.uri(),
                    Map.of("location", List.of("https://cas.jlu.edu.cn/tpass/login?service=https://ilearntec.jlu.edu.cn/")),
                    "");
        });

        List<IlearnTerm> terms = service.listTerms(USER_ID);
        assertThat(terms).containsExactly(new IlearnTerm("t-2026", "2025-2026", "2", "春季", "2025-2026 春季学期", true));

        List<IlearnCourse> courses = service.listCourses(USER_ID, "2025-2026", "2");
        assertThat(courses).singleElement().satisfies(c -> {
            assertThat(c.classId()).isEqualTo("cls-100");
            assertThat(c.courseName()).isEqualTo("操作系统");
        });

        List<IlearnRecord> records = service.listRecords(USER_ID, "t-2026", "cls-100");
        assertThat(records).singleElement().satisfies(r -> {
            assertThat(r.resourceId()).isEqualTo("res-88");
            assertThat(r.title()).isEqualTo("进程调度");
        });

        // 触发跳转 CAS 登录页时自动清除本地会话并抛 IlearnSessionExpiredException。
        assertThatThrownBy(() -> service.listCourses(USER_ID, "2024-2025", "1"))
                .isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(dbSessions).doesNotContainKey(USER_ID);
    }

    @Test
    void importsHdmiVideoAndOfficialSubtitleBeforePublishingPreprocessMessage() throws Exception {
        seedPersistedSession();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists?resourceId=res-88")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo?resourceId=res-88")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {
                          "data": {
                            "title": "进程调度",
                            "phaseUrl": "https://ilearnres.jlu.edu.cn/sub/res-88.vtt",
                            "videoList": [
                              {"videoPath": "https://ilearnres.jlu.edu.cn/media/teacher.mp4"},
                              {"videoPath": "https://ilearnres.jlu.edu.cn/media/hdmi.mp4"}
                            ]
                          }
                        }
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/hdmi.mp4")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("SESSION=persisted-cookie");
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{1, 2, 3, 4});
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/sub/res-88.vtt")) {
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("text/vtt")),
                        "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\n今天讲进程调度\n".getBytes(StandardCharsets.UTF_8));
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        Material created = new Material();
        created.setId(55L);
        created.setMaterialType(MaterialType.VIDEO);
        created.setTitle("操作系统 第6周");
        when(materialService.create("VIDEO", "操作系统 第6周", USER_ID)).thenReturn(created);
        Material refreshed = new Material();
        refreshed.setId(55L);
        refreshed.setDurationSec(4);
        when(materialMapper.selectById(55L)).thenReturn(refreshed);

        AtomicReference<byte[]> uploadedBytes = new AtomicReference<>();
        doAnswer(invocation -> {
            uploadedBytes.set(invocation.getArgument(1, InputStream.class).readAllBytes());
            return null;
        }).when(storageProvider).putObject(any(), any(), eq(4L), eq("video/mp4"));

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-88", "操作系统 第6周", "HDMI", true);

        assertThat(result.subtitleImported()).isTrue();
        assertThat(result.perspective()).isEqualTo("HDMI");
        assertThat(result.material().getId()).isEqualTo(55L);
        assertThat(result.material().getDurationSec()).isEqualTo(4);
        assertThat(uploadedBytes.get()).containsExactly(1, 2, 3, 4);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AsrSegment>> segmentsCaptor = ArgumentCaptor.forClass(List.class);
        var order = inOrder(videoTranscriptionService, preprocessProducer);
        order.verify(videoTranscriptionService).saveImportedSegments(eq(55L), segmentsCaptor.capture());
        order.verify(preprocessProducer).publish(new PreprocessMessage(55L));
        assertThat(segmentsCaptor.getValue())
                .containsExactly(new AsrSegment(1_000L, 4_000L, "今天讲进程调度", null));
    }

    @Test
    void teacherPerspectiveSelectsIndexZeroAndDisablingSubtitleSkipsPhaseUrl() throws Exception {
        seedPersistedSession();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {
                          "data": {
                            "phaseUrl": "https://ilearnres.jlu.edu.cn/sub/should-not-fetch.vtt",
                            "videoList": [
                              {"videoPath": "https://ilearnres.jlu.edu.cn/media/teacher.mp4"},
                              {"videoPath": "https://ilearnres.jlu.edu.cn/media/hdmi.mp4"}
                            ]
                          }
                        }
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/teacher.mp4")) {
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{7, 8});
            }
            throw new AssertionError("Should not request: " + url);
        });

        Material created = new Material();
        created.setId(56L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "教师画面", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-89", "教师画面", "TEACHER", false);

        assertThat(result.subtitleImported()).isFalse();
        assertThat(result.perspective()).isEqualTo("TEACHER");
        verify(videoTranscriptionService, never()).saveImportedSegments(anyLong(), any());
        verify(preprocessProducer).publish(new PreprocessMessage(56L));
    }

    @Test
    void subtitleFailureDoesNotBlockImportAndExternalRedirectDropsJluCookies() throws Exception {
        seedPersistedSession();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {
                          "data": {
                            "phaseUrl": "https://ilearnres.jlu.edu.cn/sub/broken.vtt",
                            "videoList": [
                              {"videoPath": "https://ilearnres.jlu.edu.cn/media/single.mp4"}
                            ]
                          }
                        }
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/single.mp4")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("SESSION=persisted-cookie");
                return streamResponse(302, request.uri(),
                        Map.of("location", List.of("https://cdn.example.org/video/single.mp4")), new byte[0]);
            }
            if (url.equals("https://cdn.example.org/video/single.mp4")) {
                // 非 jlu.edu.cn 域名绝不携带学在吉大会话 Cookie。
                assertThat(request.headers().firstValue("Cookie")).isEmpty();
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{5, 6, 7});
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/sub/broken.vtt")) {
                return streamResponse(500, request.uri(), Map.of(), new byte[0]);
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        Material created = new Material();
        created.setId(57L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "单机位回退", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-90", "单机位回退", "HDMI", true);

        assertThat(result.subtitleImported()).isFalse();
        assertThat(result.perspective()).isEqualTo("HDMI");
        verify(videoTranscriptionService, never()).saveImportedSegments(anyLong(), any());
        verify(preprocessProducer).publish(new PreprocessMessage(57L));
    }

    @Test
    void blocksPrivateIpAddressInVideoDownloadAndRedirect() throws Exception {
        seedPersistedSession();
        IlearnService ssrfService = buildService(host -> "evil.example.com".equals(host)
                ? new InetAddress[]{ipv4(10, 0, 0, 8)}
                : new InetAddress[]{publicIp});

        stubRedirectToHost(
                "http://evil.example.com/secret.mp4");

        assertThatThrownBy(() -> ssrfService.importLectureVideo(USER_ID, "res-ssrf", "SSRF", "HDMI", false))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("内网");

        verifyNoInteractions(storageProvider, materialService, preprocessProducer);
    }

    @Test
    void jluHostResolvingToCampusPrivateAddressIsAllowed() throws Exception {
        InetAddress[] campus = {ipv4(10, 20, 30, 40), ipv4(172, 16, 5, 6), ipv4(192, 168, 1, 9), ipv4(100, 64, 1, 2), ipv4(198, 18, 0, 7)};
        for (InetAddress address : campus) {
            seedPersistedSession();
            IlearnService campusService = buildService(host -> new InetAddress[]{address});
            stubHttp(new ArrayList<>(), request -> {
                String url = request.uri().toString();
                if (url.contains("/selectLanguageExists")) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
                }
                if (url.contains("/videoClassInfo")) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                            {"data": {"videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/campus.mp4"}]}}
                            """);
                }
                if (url.equals("https://ilearnres.jlu.edu.cn/media/campus.mp4")) {
                    return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{1, 2, 3});
                }
                throw new AssertionError("Unexpected request: " + url);
            });
            Material created = new Material();
            created.setId(70L);
            created.setMaterialType(MaterialType.VIDEO);
            when(materialService.create("VIDEO", "校内私网", USER_ID)).thenReturn(created);

            ImportLectureResult result = campusService.importLectureVideo(USER_ID, "res-campus", "校内私网", "HDMI", false);

            assertThat(result.perspective()).isEqualTo("HDMI");
        }
    }

    @Test
    void jluHostResolvingToLoopbackOrLinkLocalIsStillRejected() throws Exception {
        for (InetAddress address : new InetAddress[]{ipv4(127, 0, 0, 1), ipv4(169, 254, 1, 1), ipv4(0, 0, 0, 0)}) {
            seedPersistedSession();
            IlearnService badService = buildService(host -> new InetAddress[]{address});
            stubHttp(new ArrayList<>(), request -> {
                String url = request.uri().toString();
                if (url.contains("/selectLanguageExists")) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
                }
                if (url.contains("/videoClassInfo")) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                            {"data": {"videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/bad.mp4"}]}}
                            """);
                }
                throw new AssertionError("Blocked target must never be requested: " + url);
            });

            assertThatThrownBy(() -> badService.importLectureVideo(USER_ID, "res-bad", "bad", "HDMI", false))
                    .isInstanceOf(VideoImportException.class)
                    .hasMessageContaining("内网");
        }
        verifyNoInteractions(storageProvider, preprocessProducer);
    }

    @Test
    void jluRedirectToNonJluPrivateHostIsRejected() throws Exception {
        seedPersistedSession();
        IlearnService mixedService = buildService(host -> host.endsWith("jlu.edu.cn")
                ? new InetAddress[]{ipv4(10, 1, 1, 1)}
                : new InetAddress[]{ipv4(192, 168, 0, 5)});
        stubRedirectToHost("http://evil.example.com/secret.mp4");

        assertThatThrownBy(() -> mixedService.importLectureVideo(USER_ID, "res-mixed", "mixed", "HDMI", false))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("内网");
        verifyNoInteractions(storageProvider, materialService, preprocessProducer);
    }

    @Test
    void nonJluHostResolvingToProxyFakeIpIsRejected() throws Exception {
        seedPersistedSession();
        IlearnService fakeIpService = buildService(host -> host.endsWith("jlu.edu.cn")
                ? new InetAddress[]{publicIp}
                : new InetAddress[]{ipv4(198, 18, 0, 7)});
        stubRedirectToHost("http://evil.example.com/secret.mp4");

        assertThatThrownBy(() -> fakeIpService.importLectureVideo(USER_ID, "res-fake", "fake", "HDMI", false))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("内网");
        verifyNoInteractions(storageProvider, materialService, preprocessProducer);
    }

    private void stubRedirectToHost(String target) throws Exception {
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {"data": {"videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/redirect.mp4"}]}}
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/redirect.mp4")) {
                return streamResponse(302, request.uri(), Map.of("location", List.of(target)), new byte[0]);
            }
            throw new AssertionError("SSRF target must never be requested: " + url);
        });
    }

    @Test
    void videoDownloadUsesLongTimeoutWhileApiAndSubtitleUseDefaultTimeout() throws Exception {
        seedPersistedSession();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                assertThat(request.timeout()).contains(IlearnClient.DEFAULT_REQUEST_TIMEOUT);
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                assertThat(request.timeout()).contains(IlearnClient.DEFAULT_REQUEST_TIMEOUT);
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {
                          "data": {
                            "phaseUrl": "https://ilearnres.jlu.edu.cn/sub/timeout.vtt",
                            "videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/large.mp4"}]
                          }
                        }
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/large.mp4")) {
                assertThat(request.timeout()).contains(IlearnClient.VIDEO_DOWNLOAD_TIMEOUT);
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{1, 2});
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/sub/timeout.vtt")) {
                assertThat(request.timeout()).contains(IlearnClient.DEFAULT_REQUEST_TIMEOUT);
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("text/vtt")),
                        "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n你好\n".getBytes(StandardCharsets.UTF_8));
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        Material created = new Material();
        created.setId(60L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "大视频超时验证", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-timeout", "大视频超时验证", "HDMI", true);
        assertThat(result.subtitleImported()).isTrue();
    }

    @Test
    void externalCdnHtmlErrorPageThrowsVideoImportExceptionWithoutClearingSession() throws Exception {
        seedPersistedSession();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {
                          "data": {
                            "videoList": [{"videoPath": "https://cdn.example.org/error-page.mp4"}]
                          }
                        }
                        """);
            }
            if (url.equals("https://cdn.example.org/error-page.mp4")) {
                return streamResponse(200, request.uri(),
                        Map.of("content-type", List.of("text/html; charset=utf-8")),
                        "<html><body>CDN Temporary Error</body></html>".getBytes(StandardCharsets.UTF_8));
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        assertThatThrownBy(() -> service.importLectureVideo(USER_ID, "res-cdn-html", "CDN错误", "HDMI", false))
                .isInstanceOf(VideoImportException.class)
                .isNotInstanceOf(IlearnSessionExpiredException.class)
                .hasMessageContaining("非视频页面");
        assertThat(dbSessions).containsKey(USER_ID);
    }

    @Test
    void withSessionPersistsRenewedAndSubdomainCookies() throws Exception {
        seedPersistedSession();
        String initialCipher = dbSessions.get(USER_ID).getCookiesCipher();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.endsWith("/termList")) {
                return textResponse(200, request.uri(),
                        Map.of(
                                "content-type", List.of("application/json"),
                                "set-cookie", List.of("RES_TOKEN=renewed-token; Path=/; Domain=.jlu.edu.cn")),
                        "{\"data\":{\"dataList\":[{\"id\":\"t1\",\"year\":\"2025-2026\",\"num\":\"2\",\"name\":\"春\",\"label\":\"2025-2026 春\",\"selected\":true}]}}");
            }
            if (url.contains("/myClassroom")) {
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .contains("SESSION=persisted-cookie")
                        .contains("RES_TOKEN=renewed-token");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[]}}");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        service.listTerms(USER_ID);

        IlearnSession updated = dbSessions.get(USER_ID);
        assertThat(updated).isNotNull();
        assertThat(updated.getCookiesCipher()).isNotEqualTo(initialCipher);
        assertThat(updated.getStudentName()).isEqualTo("测试同学");
        assertThat(updated.getStudentNo()).isEqualTo("20220001");

        // 第二次独立调用从数据库重新加载会话，应自动携带更新后的 Cookie。
        service.listCourses(USER_ID, "2025-2026", "2");
        assertThat(recorded).hasSize(2);
    }

    @Test
    void multiPathJsessionIdKeepsSpecificPathFirstWithoutOverwritingRoot() throws Exception {
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-MP\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"stu\"/><input id=\"password\" value=\"pwd\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-I\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-MP\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://ilearntec.jlu.edu.cn/")), "");
            }
            if (url.equals("https://ilearntec.jlu.edu.cn/")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=root-sid; Path=/; HttpOnly")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/coursecenter/main/index")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=course-sid; Path=/coursecenter; HttpOnly")), "ok");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://ilearntec.jlu.edu.cn/studycenter/platform/main/index")), "");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=study-sid; Path=/studycenter; HttpOnly")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                assertThat(request.headers().firstValue("Content-Type")).contains("text/plain; charset=UTF-8");
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .isEqualTo("JSESSIONID=study-sid; JSESSIONID=root-sid");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"陈同学\",\"studyNo\":\"20230001\",\"schoolName\":\"计算机学院\"}}");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/common/termList")) {
                assertThat(request.headers().firstValue("Content-Type")).contains("text/plain; charset=UTF-8");
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .isEqualTo("JSESSIONID=study-sid; JSESSIONID=root-sid");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"t1\",\"year\":\"2025-2026\",\"num\":\"2\",\"name\":\"春\",\"label\":\"2025-2026 春\",\"selected\":true}]}}");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        LoginResult login = service.login(USER_ID, "20230001", "pwd");
        assertThat(login.status()).isEqualTo("SUCCESS");

        // 持久化落库再恢复后，/studycenter 仍排在最前且不被 Path=/ 覆盖。
        List<IlearnTerm> terms = service.listTerms(USER_ID);
        assertThat(terms).hasSize(1);
    }

    @Test
    void fetchVideoClassInfoCallsZhwkSelectLanguageExistsPath() throws Exception {
        seedPersistedSession();
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId=res-zhwk")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/videoclass/videoClassInfo?resourceId=res-zhwk")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"videoList\":[{\"videoPath\":\"https://ilearnres.jlu.edu.cn/media/v.mp4\"}]}}");
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/v.mp4")) {
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{1, 2});
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        Material created = new Material();
        created.setId(61L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "zhwk路径测试", USER_ID)).thenReturn(created);

        service.importLectureVideo(USER_ID, "res-zhwk", "zhwk路径测试", "HDMI", false);

        assertThat(recorded.stream().map(r -> r.uri().toString()))
                .contains(IlearnClient.ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId=res-zhwk");
    }

    @Test
    void code5101UnauthorizedPayloadClearsSessionAndThrowsSessionExpired() throws Exception {
        seedPersistedSession();
        stubHttp(new ArrayList<>(), request -> textResponse(200, request.uri(),
                Map.of("content-type", List.of("application/json")),
                "{\"code\":\"5101\",\"data\":null,\"location\":\"https://ilearn.jlu.edu.cn/cas-server/login?service=https%3A%2F%2Filearntec.jlu.edu.cn%2F\",\"message\":\"无权访问\",\"status\":\"0\"}"));

        assertThatThrownBy(() -> service.listTerms(USER_ID))
                .isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(dbSessions).doesNotContainKey(USER_ID);
    }

    @Test
    void studyCenterStepRetriesAfterHttp500AndSendsDefaultAcceptHeader() throws Exception {
        List<HttpRequest> recorded = new ArrayList<>();
        AtomicInteger studyCenterAttempts = new AtomicInteger();

        stubHttp(recorded, request -> {
            assertThat(request.headers().firstValue("Accept")).contains("*/*");
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-500\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"stu500\"/><input id=\"password\" value=\"pwd500\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-I\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-500\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")
                    || url.equals(IlearnClient.ILEARNTEC + "/coursecenter/main/index")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=course-cookie; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                int attempt = studyCenterAttempts.incrementAndGet();
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://ilearntec.jlu.edu.cn/studycenter/platform/main/index?ticket=ST-SC-" + attempt)),
                        "");
            }
            if (url.startsWith(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-SC-1")) {
                return textResponse(500, request.uri(), Map.of("content-type", List.of("text/html")),
                        "<html><body>500 Internal Server Error</body></html>");
            }
            if (url.startsWith(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-SC-2")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=study-ok; Path=/studycenter")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("JSESSIONID=study-ok");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"赵同学\",\"studyNo\":\"20230005\",\"schoolName\":\"软件学院\"}}");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        LoginResult result = service.login(USER_ID, "20230005", "pwd500");

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.session()).isNotNull();
        assertThat(result.session().studentName()).isEqualTo("赵同学");
        assertThat(studyCenterAttempts.get()).isEqualTo(2);
        assertThat(dbSessions).containsKey(USER_ID);
    }

    @Test
    void studyCenterStepClearsStaleSessionOnThirdAttemptAndGetUserInfoFallsBackOn5101() throws Exception {
        AtomicInteger casStudyAttempts = new AtomicInteger();
        AtomicInteger userInfoAttempts = new AtomicInteger();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-FB\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"stufb\"/><input id=\"password\" value=\"pwdfb\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-I\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-FB\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")
                    || url.equals(IlearnClient.ILEARNTEC + "/coursecenter/main/index")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=stale-session; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                casStudyAttempts.incrementAndGet();
                return textResponse(500, request.uri(), Map.of(), "err");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).doesNotContain("SESSION=stale-session");
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=fresh-session; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                userInfoAttempts.incrementAndGet();
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("SESSION=fresh-session");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"周同学\",\"studyNo\":\"20230006\",\"schoolName\":\"数学学院\"}}");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        LoginResult result = service.login(USER_ID, "20230006", "pwdfb");

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.session().studentName()).isEqualTo("周同学");
        assertThat(casStudyAttempts.get()).isEqualTo(2);
        assertThat(userInfoAttempts.get()).isEqualTo(1);
    }

    @Test
    void getUserInfo5101TriggersSingleStudyCenterFallbackAndSucceeds() throws Exception {
        AtomicInteger userInfoAttempts = new AtomicInteger();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "GET".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input name=\"lt\" value=\"LT-5101\"/><input name=\"execution\" value=\"e1s1\"/>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/login") && "POST".equals(request.method())) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"stu5101\"/><input id=\"password\" value=\"pwd5101\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-I\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-5101\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")
                    || url.equals(IlearnClient.ILEARNTEC + "/coursecenter/main/index")
                    || url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=old-session; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).doesNotContain("SESSION=old-session");
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=recovered-session; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                if (userInfoAttempts.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                            "{\"code\":\"5101\",\"data\":null,\"location\":\"https://ilearn.jlu.edu.cn/cas-server/login\",\"message\":\"无权访问\",\"status\":\"0\"}");
                }
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("SESSION=recovered-session");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"吴同学\",\"studyNo\":\"20230007\",\"schoolName\":\"物理学院\"}}");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        LoginResult result = service.login(USER_ID, "20230007", "pwd5101");

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(result.session().studentName()).isEqualTo("吴同学");
        assertThat(userInfoAttempts.get()).isEqualTo(2);
    }

    @Test
    void importLectureVideoTransparentlyCompletesIlearnresCasSsoWithCastgcAndPersistsSubdomainCookie() throws Exception {
        seedPersistedSessionWithCastgc();
        String initialCipher = dbSessions.get(USER_ID).getCookiesCipher();
        List<HttpRequest> recorded = new ArrayList<>();

        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId=res-sso")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARN_CAS + "/login?service=https%3A%2F%2Filearnres.jlu.edu.cn%2Fresource-center%2Fzhwk%2FselectLanguageExists%3FresourceId%3Dres-sso")),
                        "");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("CASTGC=TGT-VALID-123");
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId=res-sso&ticket=ST-RES-1")),
                        "");
            }
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/zhwk/selectLanguageExists?resourceId=res-sso&ticket=ST-RES-1")) {
                return textResponse(200, request.uri(),
                        Map.of(
                                "content-type", List.of("application/json"),
                                "set-cookie", List.of("JSESSIONID=res-sid-1; Path=/resource-center; Domain=ilearnres.jlu.edu.cn")),
                        "{\"data\":true}");
            }
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/videoclass/videoClassInfo?resourceId=res-sso")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("JSESSIONID=res-sid-1");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"resourceName\":\"计算机网络 第1讲\",\"videoList\":[{\"videoPath\":\"https://ilearnres.jlu.edu.cn/media/net.mp4\"}]}}");
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/net.mp4")) {
                assertThat(request.headers().firstValue("Referer")).contains(IlearnClient.ILEARNRES + "/");
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{1, 2, 3});
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        Material created = new Material();
        created.setId(71L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "计算机网络 第1讲", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-sso", null, "HDMI", false);

        assertThat(result.material().getId()).isEqualTo(71L);
        assertThat(dbSessions).containsKey(USER_ID);
        assertThat(dbSessions.get(USER_ID).getCookiesCipher()).isNotEqualTo(initialCipher);
        IlearnSessionStore.StoredSession stored = sessionStore.load(USER_ID).orElseThrow();
        assertThat(stored.cookies())
                .anyMatch(c -> "JSESSIONID".equals(c.name()) && "ilearnres.jlu.edu.cn".equals(c.domain()) && "res-sid-1".equals(c.value()));
    }

    @Test
    void expiredCastgcReturningCasHtmlOrRedirectingToTpassClearsSessionAndThrows() throws Exception {
        // 情形 1：CASTGC 在服务端已失效，cas-server/login 返回 200 HTML 登录表单。
        seedPersistedSessionWithCastgc();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARN_CAS + "/login?service=https%3A%2F%2Filearnres.jlu.edu.cn%2F")),
                        "");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("text/html; charset=utf-8")),
                        "<html><body><form id=\"fm1\">CAS Login</form></body></html>");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        assertThatThrownBy(() -> service.importLectureVideo(USER_ID, "res-exp-1", "失效1", "HDMI", false))
                .isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(dbSessions).doesNotContainKey(USER_ID);

        // 情形 2：重定向到 cas.jlu.edu.cn/tpass/login。
        seedPersistedSessionWithCastgc();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.CAS_BASE + "/login?service=https%3A%2F%2Filearnres.jlu.edu.cn%2F")),
                        "");
            }
            throw new AssertionError("Must not follow tpass login redirect: " + url);
        });

        assertThatThrownBy(() -> service.importLectureVideo(USER_ID, "res-exp-2", "失效2", "HDMI", false))
                .isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(dbSessions).doesNotContainKey(USER_ID);
    }

    @Test
    void videoClassInfo5101WithCasLocationFollowsSsoAndRetriesSuccessfully() throws Exception {
        seedPersistedSessionWithCastgc();
        AtomicInteger infoAttempts = new AtomicInteger();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists?resourceId=res-5101")) {
                return textResponse(404, request.uri(), Map.of(), "");
            }
            if (url.equals(IlearnClient.ILEARNRES + "/resource-center/videoclass/videoClassInfo?resourceId=res-5101")) {
                if (infoAttempts.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                            "{\"code\":5101,\"msg\":\"无权访问\",\"location\":\"https://ilearn.jlu.edu.cn/cas-server/login?service=https%3A%2F%2Filearnres.jlu.edu.cn%2F\"}");
                }
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("JSESSIONID=res-sid-5101");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"resourceName\":\"编译原理 第2讲\",\"videoList\":[{\"videoPath\":\"https://ilearnres.jlu.edu.cn/media/comp.mp4\"}]}}");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARNRES + "/?ticket=ST-RES-5101")), "");
            }
            if (url.equals(IlearnClient.ILEARNRES + "/?ticket=ST-RES-5101")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=res-sid-5101; Path=/; Domain=ilearnres.jlu.edu.cn")), "ok");
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/comp.mp4")) {
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{9, 9});
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        Material created = new Material();
        created.setId(72L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "编译原理 第2讲", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-5101", null, "HDMI", false);

        assertThat(result.material().getId()).isEqualTo(72L);
        assertThat(infoAttempts.get()).isEqualTo(2);
        assertThat(dbSessions).containsKey(USER_ID);
    }

    @Test
    void listRecordsPrefersLiveRecordNameAndVideoClassInfoPrefersResourceName() throws Exception {
        seedPersistedSessionWithCastgc();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/getLiveAndRecordInfoList")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"r1\",\"resourceId\":\"res-title\",\"liveRecordName\":\"第三讲 傅里叶变换\",\"title\":\"旧标题\",\"courseName\":\"信号与系统\"}]}}");
            }
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"resourceName\":\"信号与系统 第3讲\",\"title\":\"通用标题\",\"videoList\":[{\"videoPath\":\"https://ilearnres.jlu.edu.cn/media/sig.mp4\"}]}}");
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/sig.mp4")) {
                return streamResponse(200, request.uri(), Map.of("content-type", List.of("video/mp4")), new byte[]{4, 5});
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        List<IlearnRecord> records = service.listRecords(USER_ID, "t1", "cls-1");
        assertThat(records).singleElement().satisfies(r -> assertThat(r.title()).isEqualTo("第三讲 傅里叶变换"));

        Material created = new Material();
        created.setId(73L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create("VIDEO", "信号与系统 第3讲", USER_ID)).thenReturn(created);

        ImportLectureResult result = service.importLectureVideo(USER_ID, "res-title", null, "HDMI", false);
        assertThat(result.material().getId()).isEqualTo(73L);
        verify(materialService).create("VIDEO", "信号与系统 第3讲", USER_ID);
    }

    @Test
    void startImportJobDownloadsByRangeAndFinishesWithMaterialId() throws Exception {
        seedPersistedSession();
        service.setRangeDownloadEngine(new RangeDownloadEngine(storageProvider, 8, 2, 0));
        byte[] full = sampleBytes(24);
        CountDownLatch releaseProbe = new CountDownLatch(1);

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {"data": {"videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/job.mp4"}]}}
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/job.mp4")) {
                IlearnTestHttp.ByteRange requested = IlearnTestHttp.range(request);
                assertThat(requested).isNotNull();
                if (requested.start() == 0L && requested.end() == 0L) {
                    // 探测请求阻塞，保证任务停在 DOWNLOADING 可被观测。
                    try {
                        releaseProbe.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                }
                return IlearnTestHttp.partial(request.uri(), full, requested.start(), requested.end(), full.length);
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        when(storageProvider.initMultipart(any())).thenReturn("job-upload-1");
        Map<Integer, byte[]> parts = new ConcurrentHashMap<>();
        doAnswer(invocation -> {
            parts.put(invocation.getArgument(1), invocation.getArgument(2, InputStream.class).readAllBytes());
            return null;
        }).when(storageProvider).uploadPart(any(), anyInt(), any(), anyLong(), any());
        AtomicReference<Integer> completedParts = new AtomicReference<>();
        doAnswer(invocation -> {
            completedParts.set(invocation.getArgument(2));
            return "ok";
        }).when(storageProvider).complete(any(), any(), anyInt());

        Material created = new Material();
        created.setId(88L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create(eq("VIDEO"), any(), eq(USER_ID))).thenReturn(created);

        String jobId = service.startImportJob(USER_ID, "res-job", "并发分段", "HDMI", false);
        assertThat(jobId).isNotBlank();

        IlearnImportJob.ImportJobView running = service.getImportJob(USER_ID, jobId);
        assertThat(running.jobId()).isEqualTo(jobId);
        assertThat(running.status()).isIn("QUEUED", "DOWNLOADING");
        assertThat(running.bytesTotal()).isZero();

        releaseProbe.countDown();
        IlearnImportJob.ImportJobView done = awaitJob(USER_ID, jobId);

        assertThat(done.status()).isEqualTo("DONE");
        assertThat(done.errorCode()).isNull();
        assertThat(done.result()).isNotNull();
        assertThat(done.result().materialId()).isEqualTo(88L);
        assertThat(done.result().perspective()).isEqualTo("HDMI");
        assertThat(done.bytesTotal()).isEqualTo(24);
        assertThat(done.bytesDone()).isEqualTo(done.bytesTotal());
        assertThat(completedParts.get()).isEqualTo(3);
        assertThat(parts.keySet()).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(join(parts)).containsExactly(full);
    }

    @Test
    void importJobFallsBackToSequentialDownloadWhenServerIgnoresRange() throws Exception {
        seedPersistedSession();
        service.setRangeDownloadEngine(new RangeDownloadEngine(storageProvider, 8, 2, 0));
        byte[] full = sampleBytes(17);
        List<String> videoRequests = new ArrayList<>();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), """
                        {"data": {"videoList": [{"videoPath": "https://ilearnres.jlu.edu.cn/media/plain.mp4"}]}}
                        """);
            }
            if (url.equals("https://ilearnres.jlu.edu.cn/media/plain.mp4")) {
                boolean ranged = IlearnTestHttp.range(request) != null;
                videoRequests.add(ranged ? "range" : "full");
                if (ranged) {
                    return streamResponse(200, request.uri(),
                            Map.of("content-type", List.of("video/mp4"), "content-length", List.of("17")), new byte[0]);
                }
                return streamResponse(200, request.uri(),
                        Map.of("content-type", List.of("video/mp4"), "content-length", List.of("17")), full);
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        AtomicReference<byte[]> uploaded = new AtomicReference<>();
        doAnswer(invocation -> {
            uploaded.set(invocation.getArgument(1, InputStream.class).readAllBytes());
            return null;
        }).when(storageProvider).putObject(any(), any(), eq(17L), eq("video/mp4"));

        Material created = new Material();
        created.setId(89L);
        created.setMaterialType(MaterialType.VIDEO);
        when(materialService.create(eq("VIDEO"), any(), eq(USER_ID))).thenReturn(created);

        String jobId = service.startImportJob(USER_ID, "res-plain", "顺序回退", "HDMI", false);
        IlearnImportJob.ImportJobView done = awaitJob(USER_ID, jobId);

        assertThat(done.status()).isEqualTo("DONE");
        assertThat(done.result().materialId()).isEqualTo(89L);
        assertThat(done.bytesDone()).isEqualTo(17);
        assertThat(done.bytesTotal()).isEqualTo(17);
        assertThat(uploaded.get()).containsExactly(full);
        assertThat(videoRequests).containsExactly("range", "full");
        verify(storageProvider, never()).initMultipart(any());
        verify(storageProvider, never()).complete(any(), any(), anyInt());
    }

    @Test
    void importJobEndsFailedWithSessionExpiredCodeAndDeletesLocalSession() throws Exception {
        seedPersistedSession();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"code\":\"5101\",\"data\":null,\"location\":\"https://ilearn.jlu.edu.cn/cas-server/login\",\"message\":\"无权访问\"}");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        String jobId = service.startImportJob(USER_ID, "res-expired", "会话过期", "HDMI", false);
        IlearnImportJob.ImportJobView failed = awaitJob(USER_ID, jobId);

        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.errorCode()).isEqualTo("ILEARN_SESSION_EXPIRED");
        assertThat(failed.result()).isNull();
        assertThat(dbSessions).doesNotContainKey(USER_ID);
        verifyNoInteractions(storageProvider);
        verify(materialService, never()).create(any(), any(), any());
    }

    @Test
    void importJobIsVisibleOnlyToItsOwnerAndUnknownIdsAreRejected() throws Exception {
        seedPersistedSession();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.contains("/selectLanguageExists")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":true}");
            }
            if (url.contains("/videoClassInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), "{\"data\":{}}");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        String jobId = service.startImportJob(USER_ID, "res-scope", "归属校验", "HDMI", false);
        awaitJob(USER_ID, jobId);

        assertThat(service.getImportJob(USER_ID, jobId).jobId()).isEqualTo(jobId);
        assertThatThrownBy(() -> service.getImportJob(8L, jobId))
                .isInstanceOf(IlearnImportJobNotFoundException.class);
        assertThatThrownBy(() -> service.getImportJob(USER_ID, "not-a-job"))
                .isInstanceOf(IlearnImportJobNotFoundException.class);
        assertThatThrownBy(() -> service.getImportJob(USER_ID, null))
                .isInstanceOf(IlearnImportJobNotFoundException.class);
    }

    @Test
    void startImportJobWithoutSessionThrowsSessionExpired() {
        assertThatThrownBy(() -> service.startImportJob(USER_ID, "res-nosession", "无会话", "HDMI", false))
                .isInstanceOf(IlearnSessionExpiredException.class);
        verifyNoInteractions(storageProvider);
    }

    @Test
    void listTermsRecoversIlearntecSessionWithValidCastgcAndPersistsNewSession() throws Exception {
        seedPersistedSessionWithCastgc();
        String initialCipher = dbSessions.get(USER_ID).getCookiesCipher();
        AtomicInteger termAttempts = new AtomicInteger();
        List<HttpRequest> recorded = new ArrayList<>();

        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/common/termList")) {
                if (termAttempts.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                            "{\"code\":5101,\"msg\":\"无权访问\"}");
                }
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .contains("SESSION=recovered-term-session")
                        .doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"t-rec\",\"year\":\"2025-2026\",\"num\":\"2\",\"name\":\"春\",\"label\":\"2025-2026 春\",\"selected\":true}]}}");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("CASTGC=TGT-VALID-123");
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-TERM-REC")),
                        "");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-TERM-REC")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=recovered-term-session; Path=/; Domain=ilearntec.jlu.edu.cn")),
                        "ok");
            }
            throw new AssertionError("Unexpected request: " + request.method() + " " + url);
        });

        List<IlearnTerm> terms = service.listTerms(USER_ID);

        assertThat(terms).containsExactly(new IlearnTerm("t-rec", "2025-2026", "2", "春", "2025-2026 春", true));
        assertThat(termAttempts.get()).isEqualTo(2);
        assertThat(recorded.stream().map(r -> r.uri().toString()))
                .noneMatch(u -> u.contains("/coursecenter/main/index"));
        assertThat(dbSessions).containsKey(USER_ID);
        assertThat(dbSessions.get(USER_ID).getCookiesCipher()).isNotEqualTo(initialCipher);
        IlearnSessionStore.StoredSession stored = sessionStore.load(USER_ID).orElseThrow();
        assertThat(stored.cookies())
                .anyMatch(c -> "SESSION".equals(c.name())
                        && "ilearntec.jlu.edu.cn".equals(c.domain())
                        && "recovered-term-session".equals(c.value()))
                .noneMatch(c -> "persisted-cookie".equals(c.value()));
    }

    @Test
    void listCoursesAndListRecordsRecoverIlearntecSessionWithValidCastgc() throws Exception {
        // listCourses 持有效 CASTGC 遇 5101 时自愈（不访问 coursecenter）。
        seedPersistedSessionWithCastgc();
        AtomicInteger courseAttempts = new AtomicInteger();
        List<HttpRequest> courseRecorded = new ArrayList<>();
        stubHttp(courseRecorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/myClassroom?termYear=2025-2026&term=2")) {
                if (courseAttempts.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                            "{\"code\":5101,\"msg\":\"无权访问\"}");
                }
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .contains("SESSION=recovered-course-session")
                        .doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"c1\",\"classId\":\"cls-rec\",\"courseId\":\"co1\",\"courseName\":\"编译原理\",\"teacherName\":\"刘老师\",\"termId\":\"t-1\"}]}}");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-CRS")),
                        "");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-CRS")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=recovered-course-session; Path=/; Domain=ilearntec.jlu.edu.cn")),
                        "ok");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        List<IlearnCourse> courses = service.listCourses(USER_ID, "2025-2026", "2");
        assertThat(courses).singleElement().satisfies(c -> assertThat(c.classId()).isEqualTo("cls-rec"));
        assertThat(courseAttempts.get()).isEqualTo(2);
        assertThat(courseRecorded.stream().map(r -> r.uri().toString()))
                .noneMatch(u -> u.contains("/coursecenter/main/index"));

        // listRecords 持有效 CASTGC 遇 5101 时先访问 coursecenter 再重建 studycenter 并重试。
        seedPersistedSessionWithCastgc();
        AtomicInteger recordAttempts = new AtomicInteger();
        List<HttpRequest> recordRecorded = new ArrayList<>();
        stubHttp(recordRecorded, request -> {
            String url = request.uri().toString();
            if (url.contains("/getLiveAndRecordInfoList")) {
                if (recordAttempts.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                            "{\"code\":5101,\"msg\":\"无权访问\"}");
                }
                assertThat(request.headers().firstValue("Cookie").orElse(""))
                        .contains("SESSION=recovered-record-session")
                        .doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"dataList\":[{\"id\":\"r1\",\"resourceId\":\"res-rec\",\"liveRecordName\":\"第一讲\"}]}}");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/coursecenter/main/index")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).doesNotContain("SESSION=persisted-cookie");
                return textResponse(200, request.uri(), Map.of(), "ok");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-REC")),
                        "");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/main/index?ticket=ST-REC")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=recovered-record-session; Path=/; Domain=ilearntec.jlu.edu.cn")),
                        "ok");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        List<IlearnRecord> records = service.listRecords(USER_ID, "t-1", "cls-rec");
        assertThat(records).singleElement().satisfies(r -> assertThat(r.resourceId()).isEqualTo("res-rec"));
        assertThat(recordAttempts.get()).isEqualTo(2);
        List<String> recordUrls = recordRecorded.stream().map(r -> r.uri().toString()).toList();
        int courseCenterIndex = recordUrls.indexOf(IlearnClient.ILEARNTEC + "/coursecenter/main/index");
        int studyCenterIndex = -1;
        for (int i = 0; i < recordUrls.size(); i++) {
            if (recordUrls.get(i).startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                studyCenterIndex = i;
                break;
            }
        }
        assertThat(courseCenterIndex).isGreaterThan(0);
        assertThat(studyCenterIndex).isGreaterThan(courseCenterIndex);
        IlearnSessionStore.StoredSession stored = sessionStore.load(USER_ID).orElseThrow();
        assertThat(stored.cookies())
                .anyMatch(c -> "SESSION".equals(c.name()) && "recovered-record-session".equals(c.value()));
    }

    @Test
    void ilearntecApiRetriesOnceAndClearsSessionWhenCastgcExpired() throws Exception {
        seedPersistedSessionWithCastgc();
        AtomicInteger termAttempts = new AtomicInteger();

        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/common/termList")) {
                termAttempts.incrementAndGet();
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"code\":5101,\"msg\":\"无权访问\"}");
            }
            if (url.startsWith(IlearnClient.ILEARN_CAS + "/login?service=")) {
                // 服务端 CASTGC 已失效时返回登录 HTML 页（200），重建后重试依旧返回 5101。
                return textResponse(200, request.uri(), Map.of("content-type", List.of("text/html; charset=utf-8")),
                        "<html><body><form id=\"fm1\">CAS Login</form></body></html>");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        assertThatThrownBy(() -> service.listTerms(USER_ID))
                .isInstanceOf(IlearnSessionExpiredException.class);
        assertThat(termAttempts.get()).isEqualTo(2);
        assertThat(dbSessions).doesNotContainKey(USER_ID);
    }

    @Test
    void startQrLoginInitializesCasSessionAndReturnsCompliantQrUrl() throws Exception {
        List<HttpRequest> recorded = new ArrayList<>();
        stubHttp(recorded, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=qr-cas-sid; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                        "<html>CAS</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                assertThat(request.headers().firstValue("Cookie").orElse("")).contains("JSESSIONID=qr-cas-sid");
                return textResponse(200, request.uri(), Map.of(), "");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        QrLoginStartResult start = service.startQrLogin(USER_ID);

        assertThat(start.uuid()).isNotBlank();
        assertThat(start.expiresInSeconds()).isEqualTo(180);
        String encodedService = java.net.URLEncoder.encode(IlearnClient.CAS_SERVICE, StandardCharsets.UTF_8);
        String truncated = encodedService.length() > 100 ? encodedService.substring(0, 100) : encodedService;
        assertThat(start.qrUrl()).isEqualTo(
                IlearnClient.CAS_BASE + "/qyQrLogin?uuid=" + java.net.URLEncoder.encode(start.uuid(), StandardCharsets.UTF_8)
                        + "&service=" + truncated);
        assertThat(recorded).hasSize(1);
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("PENDING");
    }

    @Test
    void pollQrLoginReturnsPendingWhenCheckResponseIsEmptyOrNonJsonObject() throws Exception {
        AtomicReference<String> checkBody = new AtomicReference<>("");
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("JSESSIONID=qr-pend; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                        "<html>CAS</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                assertThat(request.headers().firstValue("Referer")).contains(
                        IlearnClient.CAS_BASE + "/login?service=" + java.net.URLEncoder.encode(IlearnClient.CAS_SERVICE, StandardCharsets.UTF_8));
                assertThat(request.headers().firstValue("X-Requested-With")).contains("XMLHttpRequest");
                return textResponse(200, request.uri(), Map.of(), checkBody.get());
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        QrLoginStartResult start = service.startQrLogin(USER_ID);

        QrLoginPollResult emptyPoll = service.pollQrLogin(USER_ID, start.uuid());
        assertThat(emptyPoll.status()).isEqualTo("PENDING");
        assertThat(emptyPoll.message()).isEqualTo("等待使用智慧吉大扫码");
        assertThat(emptyPoll.session()).isNull();

        checkBody.set("   ");
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("PENDING");

        checkBody.set("null");
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("PENDING");

        checkBody.set("not-json");
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("PENDING");
    }

    @Test
    void pollQrLoginCompletesSsoIdempotentlyViaCasTransitAndRedirectUrlFallback() throws Exception {
        // 情形 1：扫码确认后通过 casLoginUrl() 直接获取中转凭据完成 6 步 SSO，且二次轮询幂等不重复发 SSO。
        List<HttpRequest> recorded1 = new ArrayList<>();
        AtomicReference<String> checkBody1 = new AtomicReference<>("");
        stubHttp(recorded1, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                if (checkBody1.get().isEmpty()) {
                    return textResponse(200, request.uri(),
                            Map.of("set-cookie", List.of("JSESSIONID=qr-init-1; Path=/tpass/; Domain=cas.jlu.edu.cn")),
                            "<html>CAS</html>");
                }
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://jwcidentity.jlu.edu.cn/iplat-pass-jlu/thirdLogin/jlu/login?ticket=CAS-QR-1")),
                        "");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")), checkBody1.get());
            }
            if (url.startsWith("https://jwcidentity.jlu.edu.cn/")) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"qr_user\"/><input id=\"password\" value=\"qr_pwd\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-QR\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-QR-1\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=qr-ilearn-session; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"孙同学\",\"studyNo\":\"20230088\",\"schoolName\":\"软件学院\"}}");
            }
            return textResponse(200, request.uri(), Map.of(), "ok");
        });

        QrLoginStartResult start1 = service.startQrLogin(USER_ID);
        checkBody1.set("{\"status\":\"confirmed\"}");

        QrLoginPollResult firstSuccess = service.pollQrLogin(USER_ID, start1.uuid());
        assertThat(firstSuccess.status()).isEqualTo("SUCCESS");
        assertThat(firstSuccess.session()).isNotNull();
        assertThat(firstSuccess.session().connected()).isTrue();
        assertThat(firstSuccess.session().studentName()).isEqualTo("孙同学");
        assertThat(dbSessions).containsKey(USER_ID);

        int requestsAfterSuccess = recorded1.size();
        QrLoginPollResult secondSuccess = service.pollQrLogin(USER_ID, start1.uuid());
        assertThat(secondSuccess).isEqualTo(firstSuccess);
        assertThat(recorded1).hasSize(requestsAfterSuccess);

        // 终态保留 30 秒，超过保留窗口后返回 EXPIRED。
        clock.advance(Duration.ofSeconds(31));
        assertThat(service.pollQrLogin(USER_ID, start1.uuid()).status()).isEqualTo("EXPIRED");

        // 情形 2：casLoginUrl() 未含中转凭据时，通过 redirect_url 兜底跳转并提取凭据完成扫码登录。
        dbSessions.clear();
        AtomicInteger casGetCount = new AtomicInteger();
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                if (casGetCount.incrementAndGet() == 1) {
                    return textResponse(200, request.uri(), Map.of(), "<html>CAS init</html>");
                }
                return textResponse(200, request.uri(), Map.of(), "<html>no transit inputs</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"redirect_url\":\"https://cas.jlu.edu.cn/tpass/qrConfirm?token=ok\"}");
            }
            if (url.equals("https://cas.jlu.edu.cn/tpass/qrConfirm?token=ok")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://jwcidentity.jlu.edu.cn/iplat-pass-jlu/thirdLogin/jlu/login?ticket=CAS-QR-2")),
                        "");
            }
            if (url.startsWith("https://jwcidentity.jlu.edu.cn/")) {
                return textResponse(200, request.uri(), Map.of(),
                        "<input id=\"username\" value=\"qr_user2\"/><input id=\"password\" value=\"qr_pwd2\"/>");
            }
            if (url.contains("get-lt=true")) {
                return textResponse(200, request.uri(), Map.of(), "jsonpcallback({\"lt\":\"LT-QR2\",\"execution\":\"e1s1\"})");
            }
            if (url.contains("isajax=true")) {
                return textResponse(200, request.uri(), Map.of(), "logincallback({\"login\":\"ok\",\"ticket\":\"ST-QR-2\"})");
            }
            if (url.startsWith(IlearnClient.ILEARN_IPLAT + "/ssoservice")) {
                return textResponse(200, request.uri(),
                        Map.of("set-cookie", List.of("SESSION=qr-ilearn-session2; Path=/; Domain=ilearntec.jlu.edu.cn")), "ok");
            }
            if (url.equals(IlearnClient.ILEARNTEC + "/studycenter/platform/public/getUserInfo")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"data\":{\"studentName\":\"钱同学\",\"studyNo\":\"20230099\",\"schoolName\":\"数学学院\"}}");
            }
            return textResponse(200, request.uri(), Map.of(), "ok");
        });

        QrLoginStartResult start2 = service.startQrLogin(USER_ID);
        QrLoginPollResult redirectSuccess = service.pollQrLogin(USER_ID, start2.uuid());
        assertThat(redirectSuccess.status()).isEqualTo("SUCCESS");
        assertThat(redirectSuccess.session()).isNotNull();
        assertThat(redirectSuccess.session().studentName()).isEqualTo("钱同学");
        assertThat(dbSessions).containsKey(USER_ID);
    }

    @Test
    void pollQrLoginReturnsExpiredForCrossUserUnknownUuidAndTimeout() throws Exception {
        stubHttp(new ArrayList<>(), request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                return textResponse(200, request.uri(), Map.of(), "<html>CAS</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                return textResponse(200, request.uri(), Map.of(), "");
            }
            throw new AssertionError("Unexpected request: " + url);
        });

        QrLoginStartResult start = service.startQrLogin(USER_ID);

        // 不存在的 uuid 返回 EXPIRED。
        assertThat(service.pollQrLogin(USER_ID, "non-existent-uuid").status()).isEqualTo("EXPIRED");
        assertThat(service.pollQrLogin(USER_ID, null).status()).isEqualTo("EXPIRED");

        // 跨用户轮询返回 EXPIRED，且不影响原用户继续轮询。
        assertThat(service.pollQrLogin(USER_ID + 1, start.uuid()).status()).isEqualTo("EXPIRED");
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("PENDING");

        // 假时钟推进超过 3 分钟后返回 EXPIRED。
        clock.advance(Duration.ofMinutes(3).plusSeconds(1));
        assertThat(service.pollQrLogin(USER_ID, start.uuid()).status()).isEqualTo("EXPIRED");

        // 新起会话后退出登录会同步清理该用户的扫码会话。
        QrLoginStartResult start2 = service.startQrLogin(USER_ID);
        service.logout(USER_ID);
        assertThat(service.pollQrLogin(USER_ID, start2.uuid()).status()).isEqualTo("EXPIRED");
    }

    @Test
    void pollQrLoginRejectsExternalRedirectUrlAndOpenRedirectHop() throws Exception {
        // 情形 1：checkQRCodeScan 直接返回非 jlu.edu.cn 外部域名 redirect_url，拒绝跟随并返回 FAILED。
        List<HttpRequest> recorded1 = new ArrayList<>();
        stubHttp(recorded1, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                return textResponse(200, request.uri(), Map.of(), "<html>no transit</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"redirect_url\":\"https://evil.example.com/steal\"}");
            }
            throw new AssertionError("Blocked external URL must never be requested: " + url);
        });

        QrLoginStartResult start1 = service.startQrLogin(USER_ID);
        QrLoginPollResult failed1 = service.pollQrLogin(USER_ID, start1.uuid());
        assertThat(failed1.status()).isEqualTo("FAILED");
        assertThat(failed1.message()).contains("域名受限");
        assertThat(failed1.session()).isNull();
        assertThat(recorded1.stream().map(r -> r.uri().getHost()))
                .doesNotContain("evil.example.com");

        // 情形 2：redirect_url 指向 jlu.edu.cn，但重定向跳到外部域名，同样拦截并拒绝请求外部地址。
        List<HttpRequest> recorded2 = new ArrayList<>();
        stubHttp(recorded2, request -> {
            String url = request.uri().toString();
            if (url.startsWith(IlearnClient.CAS_BASE + "/login")) {
                return textResponse(200, request.uri(), Map.of(), "<html>no transit</html>");
            }
            if (url.startsWith(IlearnClient.CAS_BASE + "/checkQRCodeScan")) {
                return textResponse(200, request.uri(), Map.of("content-type", List.of("application/json")),
                        "{\"redirectUrl\":\"https://cas.jlu.edu.cn/tpass/openRedirect\"}");
            }
            if (url.equals("https://cas.jlu.edu.cn/tpass/openRedirect")) {
                return textResponse(302, request.uri(),
                        Map.of("location", List.of("https://evil.example.com/phishing")), "");
            }
            throw new AssertionError("Blocked open redirect target must never be requested: " + url);
        });

        QrLoginStartResult start2 = service.startQrLogin(USER_ID);
        QrLoginPollResult failed2 = service.pollQrLogin(USER_ID, start2.uuid());
        assertThat(failed2.status()).isEqualTo("FAILED");
        assertThat(failed2.message()).contains("域名受限");
        assertThat(recorded2.stream().map(r -> r.uri().getHost()))
                .doesNotContain("evil.example.com");
    }

    private IlearnImportJob.ImportJobView awaitJob(long userId, String jobId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        IlearnImportJob.ImportJobView view = null;
        while (System.nanoTime() < deadline) {
            view = service.getImportJob(userId, jobId);
            if ("DONE".equals(view.status()) || "FAILED".equals(view.status())) {
                return view;
            }
            Thread.sleep(20);
        }
        return view;
    }

    private static byte[] sampleBytes(int length) {
        byte[] data = new byte[length];
        for (int index = 0; index < length; index++) {
            data[index] = (byte) ((index * 17 + 5) & 0xff);
        }
        return data;
    }

    private static byte[] join(Map<Integer, byte[]> parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        parts.keySet().stream().sorted().forEach(partNo -> out.write(parts.get(partNo), 0, parts.get(partNo).length));
        return out.toByteArray();
    }

    private void seedPersistedSessionWithCastgc() {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpCookie sessionCookie = new HttpCookie("SESSION", "persisted-cookie");
        sessionCookie.setDomain("ilearntec.jlu.edu.cn");
        sessionCookie.setPath("/");
        cm.getCookieStore().add(URI.create("https://ilearntec.jlu.edu.cn/"), sessionCookie);

        HttpCookie castgc = new HttpCookie("CASTGC", "TGT-VALID-123");
        castgc.setDomain("ilearn.jlu.edu.cn");
        castgc.setPath("/cas-server/");
        cm.getCookieStore().add(URI.create("https://ilearn.jlu.edu.cn/cas-server/"), castgc);

        sessionStore.save(USER_ID, new IlearnSessionStore.StudentInfo("测试同学", "20220001", "计算机学院"), cm);
    }

    private void seedPersistedSession() {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpCookie cookie = new HttpCookie("SESSION", "persisted-cookie");
        cookie.setDomain(".jlu.edu.cn");
        cookie.setPath("/");
        cm.getCookieStore().add(URI.create("https://jlu.edu.cn/"), cookie);
        sessionStore.save(USER_ID, new IlearnSessionStore.StudentInfo("测试同学", "20220001", "计算机学院"), cm);
    }

    private IlearnService buildService(HostAddressResolver resolver) {
        IlearnClient client = new IlearnClient(httpClient, resolver, objectMapper, clock);
        return new IlearnService(authConfigService, sessionStore, client,
                materialService, materialMapper, storageProvider, videoTranscriptionService, preprocessProducer, clock);
    }

    @SuppressWarnings("unchecked")
    private void stubHttp(List<HttpRequest> recorded, java.util.function.Function<HttpRequest, HttpResponse<?>> responder)
            throws Exception {
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(invocation -> {
                    HttpRequest request = invocation.getArgument(0);
                    recorded.add(request);
                    return responder.apply(request);
                });
    }

    private static InetAddress ipv4(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static HttpResponse<String> textResponse(int status, URI uri, Map<String, List<String>> headers, String body) {
        return new FakeResponse<>(status, headers, body, uri);
    }

    private static HttpResponse<byte[]> bytesResponse(int status, URI uri, Map<String, List<String>> headers, byte[] body) {
        return new FakeResponse<>(status, headers, body, uri);
    }

    private static HttpResponse<InputStream> streamResponse(int status, URI uri, Map<String, List<String>> headers, byte[] body) {
        return new FakeResponse<>(status, headers, new ByteArrayInputStream(body), uri);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private static final class FakeResponse<T> implements HttpResponse<T> {
        private final int status;
        private final HttpHeaders headers;
        private final T body;
        private final URI uri;

        private FakeResponse(int status, Map<String, List<String>> headers, T body, URI uri) {
            this.status = status;
            Map<String, List<String>> normalized = new HashMap<>();
            headers.forEach((k, v) -> normalized.put(k.toLowerCase(Locale.ROOT), v));
            this.headers = HttpHeaders.of(normalized, (k, v) -> true);
            this.body = body;
            this.uri = uri;
        }

        @Override
        public int statusCode() {
            return status;
        }

        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public T body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return uri;
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
