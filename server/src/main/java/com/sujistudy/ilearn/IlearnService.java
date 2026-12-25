package com.sujistudy.ilearn;

import com.sujistudy.asr.AsrSegment;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PreprocessMessage;
import com.sujistudy.service.PreprocessProducer;
import com.sujistudy.service.TaskQueueGateway;
import com.sujistudy.service.VideoTranscriptionService;
import com.sujistudy.storage.StorageProvider;
import com.sujistudy.videoimport.VideoImportException;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Service
public class IlearnService {

    private static final Logger LOGGER = LoggerFactory.getLogger(IlearnService.class);
    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(10);
    private static final Duration QR_LOGIN_TTL = Duration.ofMinutes(3);
    private static final Duration QR_RESULT_RETENTION = Duration.ofSeconds(30);
    private static final int MAX_TITLE_CODE_POINTS = 200;
    private static final Duration JOB_RETENTION = Duration.ofMinutes(30);
    static final int MAX_CONCURRENT_IMPORTS = 2;

    private final AuthConfigService authConfigService;
    private final IlearnSessionStore sessionStore;
    private final IlearnClient client;
    private final MaterialService materialService;
    private final MaterialMapper materialMapper;
    private final StorageProvider storageProvider;
    private final VideoTranscriptionService videoTranscriptionService;
    private TaskQueueGateway taskQueueGateway;
    private final Clock clock;
    private final ConcurrentHashMap<Long, PendingChallenge> pendingChallenges = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingQrLogin> pendingQrLogins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, IlearnImportJob> importJobs = new ConcurrentHashMap<>();
    private final ExecutorService importExecutor = new ThreadPoolExecutor(MAX_CONCURRENT_IMPORTS, MAX_CONCURRENT_IMPORTS,
            0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "ilearn-import");
                thread.setDaemon(true);
                return thread;
            });
    private volatile RangeDownloadEngine rangeEngine;

    @Autowired
    public IlearnService(AuthConfigService authConfigService,
                         IlearnSessionStore sessionStore,
                         IlearnClient client,
                         MaterialService materialService,
                         MaterialMapper materialMapper,
                         StorageProvider storageProvider,
                         VideoTranscriptionService videoTranscriptionService,
                         @Nullable PreprocessProducer preprocessProducer) {
        this(authConfigService, sessionStore, client, materialService, materialMapper,
                storageProvider, videoTranscriptionService, preprocessProducer, Clock.systemUTC());
    }

    IlearnService(AuthConfigService authConfigService,
                  IlearnSessionStore sessionStore,
                  IlearnClient client,
                  MaterialService materialService,
                  MaterialMapper materialMapper,
                  StorageProvider storageProvider,
                  VideoTranscriptionService videoTranscriptionService,
                  PreprocessProducer preprocessProducer,
                  Clock clock) {
        this.authConfigService = authConfigService;
        this.sessionStore = sessionStore;
        this.client = client;
        this.materialService = materialService;
        this.materialMapper = materialMapper;
        this.storageProvider = storageProvider;
        this.videoTranscriptionService = videoTranscriptionService;
        this.taskQueueGateway = preprocessProducer == null ? null : TaskQueueGateway.preprocessOnly(preprocessProducer);
        this.clock = clock;
        this.rangeEngine = RangeDownloadEngine.fromEnvironment(storageProvider);
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
    }

    public IlearnSessionView getSession(Long userId) {
        requireLocalMode();
        return sessionStore.load(userId)
                .map(IlearnSessionStore.StoredSession::toView)
                .orElseGet(IlearnSessionView::disconnected);
    }

    public LoginResult login(Long userId, String username, String password) {
        requireLocalMode();
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new IllegalArgumentException("请填写学号或工号和密码");
        }
        pendingChallenges.remove(userId);
        clearUserQrLogins(userId);
        CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);

        IlearnClient.CasLoginStep step = client.submitCasLogin(cookieManager, username.strip(), password);
        return switch (step.outcome()) {
            case WRONG_PASSWORD -> new LoginResult("WRONG_PASSWORD", step.message(), null);
            case NEED_WECHAT_CODE -> {
                pendingChallenges.put(userId, new PendingChallenge(
                        cookieManager,
                        step.lt(),
                        step.execution(),
                        step.eventId(),
                        clock.instant().plus(CHALLENGE_TTL)));
                yield new LoginResult("NEED_WECHAT_CODE", step.message(), null);
            }
            case TRANSIT_READY -> {
                try {
                    IlearnSessionView sessionView = finishSsoAndPersist(
                            userId, cookieManager, step.casUsername(), step.casPassword());
                    yield new LoginResult("SUCCESS", "登录成功", sessionView);
                } catch (IlearnSessionExpiredException | VideoImportException exception) {
                    yield new LoginResult("FAILED", exception.getMessage(), null);
                }
            }
            default -> new LoginResult("FAILED",
                    step.message() == null ? "登录失败，请稍后重试" : step.message(), null);
        };
    }

    public CaptchaImage fetchCaptcha(Long userId) {
        requireLocalMode();
        PendingChallenge challenge = requireValidChallenge(userId);
        return client.fetchCaptcha(challenge.cookieManager());
    }

    public WechatCodeResult requestWechatCode(Long userId, String imageCaptcha) {
        requireLocalMode();
        if (imageCaptcha == null || imageCaptcha.isBlank()) {
            throw new IllegalArgumentException("请输入图形验证码");
        }
        PendingChallenge challenge = validChallengeOrNull(userId);
        if (challenge == null) {
            return new WechatCodeResult("SESSION_EXPIRED", "二次认证会话已过期，请重新登录");
        }
        WechatCodeResult result = client.requestWechatCode(challenge.cookieManager(), imageCaptcha);
        if ("SESSION_EXPIRED".equals(result.status())) {
            pendingChallenges.remove(userId);
        }
        return result;
    }

    public LoginResult verifyWechatLogin(Long userId, String imageCaptcha, String wechatCode) {
        requireLocalMode();
        if (imageCaptcha == null || imageCaptcha.isBlank() || wechatCode == null || wechatCode.isBlank()) {
            throw new IllegalArgumentException("请输入图形验证码和微信验证码");
        }
        PendingChallenge challenge = validChallengeOrNull(userId);
        if (challenge == null) {
            return new LoginResult("SESSION_EXPIRED", "二次认证会话已过期，请重新登录", null);
        }

        IlearnClient.CasLoginStep step = client.submitWechatVerification(
                challenge.cookieManager(),
                challenge.lt(),
                challenge.execution(),
                challenge.eventId(),
                imageCaptcha,
                wechatCode);

        return switch (step.outcome()) {
            case TRANSIT_READY -> {
                try {
                    IlearnSessionView sessionView = finishSsoAndPersist(
                            userId, challenge.cookieManager(), step.casUsername(), step.casPassword());
                    pendingChallenges.remove(userId);
                    yield new LoginResult("SUCCESS", "登录成功", sessionView);
                } catch (IlearnSessionExpiredException | VideoImportException exception) {
                    yield new LoginResult("FAILED", exception.getMessage(), null);
                }
            }
            case WRONG_CODE -> {
                pendingChallenges.put(userId, new PendingChallenge(
                        challenge.cookieManager(),
                        step.lt(),
                        step.execution(),
                        step.eventId(),
                        challenge.expiresAt()));
                yield new LoginResult("WRONG_CODE", step.message(), null);
            }
            case SESSION_EXPIRED -> {
                pendingChallenges.remove(userId);
                yield new LoginResult("SESSION_EXPIRED", step.message(), null);
            }
            default -> new LoginResult("FAILED",
                    step.message() == null ? "二次认证失败，请重试" : step.message(), null);
        };
    }

    public QrLoginStartResult startQrLogin(Long userId) {
        requireLocalMode();
        purgeExpiredQrLogins();
        clearUserQrLogins(userId);
        pendingChallenges.remove(userId);
        String uuid = UUID.randomUUID().toString();
        CookieManager cookieManager = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        String qrUrl = client.initQrLogin(cookieManager, uuid);
        pendingQrLogins.put(uuid, new PendingQrLogin(uuid, userId, cookieManager, clock.instant().plus(QR_LOGIN_TTL)));
        return new QrLoginStartResult(uuid, qrUrl, (int) QR_LOGIN_TTL.toSeconds());
    }

    public QrLoginPollResult pollQrLogin(Long userId, String uuid) {
        requireLocalMode();
        purgeExpiredQrLogins();
        PendingQrLogin pending = isBlankOrNull(uuid) ? null : pendingQrLogins.get(uuid);
        if (pending == null || !pending.userId().equals(userId)) {
            return new QrLoginPollResult("EXPIRED", "二维码已失效，请刷新重试", null);
        }
        synchronized (pending) {
            if (pending.terminalResult() != null) {
                return pending.terminalResult();
            }
            if (clock.instant().isAfter(pending.expiresAt())) {
                pendingQrLogins.remove(uuid, pending);
                return new QrLoginPollResult("EXPIRED", "二维码已过期，请刷新重试", null);
            }
            IlearnClient.CasLoginStep step = client.pollQrLoginStatus(pending.cookieManager(), uuid);
            return switch (step.outcome()) {
                case QR_PENDING -> new QrLoginPollResult(
                        "PENDING", messageOrDefault(step.message(), "等待使用智慧吉大扫码"), null);
                case TRANSIT_READY -> {
                    QrLoginPollResult result;
                    try {
                        IlearnSessionView sessionView = finishSsoAndPersist(
                                userId, pending.cookieManager(), step.casUsername(), step.casPassword());
                        result = new QrLoginPollResult("SUCCESS", "登录成功", sessionView);
                    } catch (IlearnSessionExpiredException | VideoImportException exception) {
                        result = new QrLoginPollResult(
                                "FAILED", messageOrDefault(exception.getMessage(), "扫码登录失败，请重试"), null);
                    }
                    pending.markTerminal(result, clock.instant());
                    yield result;
                }
                default -> {
                    QrLoginPollResult result = new QrLoginPollResult(
                            "FAILED", messageOrDefault(step.message(), "扫码登录失败，请稍后重试"), null);
                    pending.markTerminal(result, clock.instant());
                    yield result;
                }
            };
        }
    }

    public void logout(Long userId) {
        requireLocalMode();
        pendingChallenges.remove(userId);
        clearUserQrLogins(userId);
        sessionStore.delete(userId);
    }

    public List<IlearnTerm> listTerms(Long userId) {
        requireLocalMode();
        return withSession(userId, client::listTerms);
    }

    public List<IlearnCourse> listCourses(Long userId, String year, String term) {
        requireLocalMode();
        if (year == null || year.isBlank() || term == null || term.isBlank()) {
            throw new IllegalArgumentException("学年和学期参数不能为空");
        }
        return withSession(userId, cm -> client.listCourses(cm, year.strip(), term.strip()));
    }

    public List<IlearnRecord> listRecords(Long userId, String termId, String classId) {
        requireLocalMode();
        if (termId == null || termId.isBlank() || classId == null || classId.isBlank()) {
            throw new IllegalArgumentException("学期编号和教学班编号不能为空");
        }
        return withSession(userId, cm -> client.listRecords(cm, termId.strip(), classId.strip()));
    }

    public ImportLectureResult importLectureVideo(Long userId, String resourceId, String title,
                                                  String perspective, boolean usePlatformSubtitle) {
        requireLocalMode();
        String normalizedResourceId = requireResourceId(resourceId);
        String normalizedPerspective = normalizePerspective(perspective);
        return doImport(userId, normalizedResourceId, title, normalizedPerspective, usePlatformSubtitle, null);
    }

    /** 提交后台导入任务，立即返回任务号。 */
    public String startImportJob(Long userId, String resourceId, String title,
                                 String perspective, boolean usePlatformSubtitle) {
        requireLocalMode();
        String normalizedResourceId = requireResourceId(resourceId);
        String normalizedPerspective = normalizePerspective(perspective);
        if (sessionStore.load(userId).isEmpty()) {
            throw new IlearnSessionExpiredException("尚未连接学在吉大或会话已过期，请重新登录");
        }
        purgeExpiredJobs();
        IlearnImportJob job = new IlearnImportJob(UUID.randomUUID().toString(), userId);
        importJobs.put(job.id(), job);
        try {
            importExecutor.execute(() -> runImportJob(job, normalizedResourceId, title,
                    normalizedPerspective, usePlatformSubtitle));
        } catch (RejectedExecutionException exception) {
            importJobs.remove(job.id());
            throw new VideoImportException("导入任务过多，请稍后重试", exception);
        }
        return job.id();
    }

    /** 只允许查询自己的任务，任务不存在或不属于该用户一律按不存在处理。 */
    public IlearnImportJob.ImportJobView getImportJob(Long userId, String jobId) {
        requireLocalMode();
        purgeExpiredJobs();
        IlearnImportJob job = jobId == null ? null : importJobs.get(jobId);
        if (job == null || !job.userId().equals(userId)) {
            throw new IlearnImportJobNotFoundException("导入任务不存在或已过期");
        }
        return job.view();
    }

    private void runImportJob(IlearnImportJob job, String resourceId, String title,
                              String perspective, boolean usePlatformSubtitle) {
        try {
            ImportLectureResult result = doImport(job.userId(), resourceId, title, perspective,
                    usePlatformSubtitle, job);
            job.markDone(new IlearnImportJob.ImportResultView(
                    result.material().getId(), result.subtitleImported(), result.perspective()), clock.instant());
        } catch (IlearnSessionExpiredException exception) {
            job.markFailed("ILEARN_SESSION_EXPIRED",
                    messageOrDefault(exception.getMessage(), "学在吉大会话已过期，请重新登录"), clock.instant());
        } catch (VideoImportException | IllegalArgumentException exception) {
            job.markFailed("IMPORT_FAILED", messageOrDefault(exception.getMessage(), "学在吉大导入失败"), clock.instant());
        } catch (RuntimeException exception) {
            LOGGER.error("学在吉大后台导入任务 {} 异常", job.id(), exception);
            job.markFailed("IMPORT_FAILED", "导入失败，请稍后重试", clock.instant());
        }
    }

    private void purgeExpiredJobs() {
        Instant threshold = clock.instant().minus(JOB_RETENTION);
        importJobs.values().removeIf(job -> job.finishedAt() != null && job.finishedAt().isBefore(threshold));
    }

    @PreDestroy
    void shutdownImportExecutor() {
        importExecutor.shutdownNow();
    }

    void setRangeDownloadEngine(RangeDownloadEngine engine) {
        this.rangeEngine = engine;
    }

    private static String requireResourceId(String resourceId) {
        if (resourceId == null || resourceId.isBlank()) {
            throw new IllegalArgumentException("录播资源编号不能为空");
        }
        return resourceId.strip();
    }

    private static String messageOrDefault(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }

    private ImportLectureResult doImport(Long userId, String resourceId, String title, String normalizedPerspective,
                                         boolean usePlatformSubtitle, IlearnImportJob job) {
        return withSession(userId, cookieManager -> {
            IlearnClient.VideoClassMetadata metadata = client.fetchVideoClassInfo(cookieManager, resourceId);
            List<String> videoUrls = metadata.videoUrls();
            if (videoUrls == null || videoUrls.isEmpty()) {
                throw new VideoImportException("未找到可导入的录播视频地址");
            }
            String chosenVideoUrl = selectVideoUrl(videoUrls, normalizedPerspective);
            if (job != null) {
                job.markDownloading("正在下载录播视频");
            }
            RangeDownloadEngine.Progress progress = new RangeDownloadEngine.Progress() {
                @Override
                public void total(long totalBytes) {
                    if (job != null) {
                        job.setTotal(totalBytes);
                    }
                }

                @Override
                public void add(long bytes) {
                    if (job != null) {
                        job.addBytes(bytes);
                    }
                }
            };

            String objectKey = "materials/import/" + UUID.randomUUID() + ".mp4";
            boolean uploaded = false;
            Path workDir = null;
            try {
                IlearnClient.VideoProbe probe = client.probeVideo(cookieManager, chosenVideoUrl);
                long size;
                if (probe.rangeSupported()) {
                    size = rangeEngine.downloadAndUpload(client, cookieManager, probe, objectKey, progress);
                    uploaded = true;
                } else {
                    workDir = Files.createTempDirectory("sujistudy-ilearn-import-");
                    Path videoFile = workDir.resolve("lecture.mp4");
                    if (probe.contentLength() > 0) {
                        progress.total(probe.contentLength());
                    }
                    size = client.downloadVideo(cookieManager, chosenVideoUrl, videoFile, progress::add);
                    if (size <= 0) {
                        throw new VideoImportException("下载的录播视频为空");
                    }
                    if (size > IlearnClient.MAX_VIDEO_BYTES) {
                        throw new VideoImportException("视频超过 4GB 上限，无法导入");
                    }
                    try (InputStream in = Files.newInputStream(videoFile)) {
                        storageProvider.putObject(objectKey, in, size, "video/mp4");
                    }
                    uploaded = true;
                }
                if (job != null) {
                    job.setTotal(size);
                    job.markFinalizing();
                }

                String materialTitle = chooseTitle(title, metadata.title(), resourceId);
                Material material = materialService.create("VIDEO", materialTitle, userId);
                material.setObjectKey(objectKey);
                material.setStatus("PROCESSING");
                material.setPreprocessStage(null);
                material.setPreprocessError(null);
                material.setPreprocessAttempt(0);
                materialMapper.updateById(material);

                boolean subtitleImported = false;
                if (usePlatformSubtitle && metadata.phaseUrl() != null && !metadata.phaseUrl().isBlank()) {
                    subtitleImported = tryImportSubtitle(cookieManager, material, metadata.phaseUrl());
                }

                try {
                    if (taskQueueGateway == null) {
                        throw new IllegalStateException("预处理任务队列未初始化");
                    }
                    taskQueueGateway.enqueuePreprocess(material.getId());
                } catch (RuntimeException exception) {
                    LOGGER.error("学在吉大导入视频材料 {} 预处理入队失败", material.getId(), exception);
                    material.setStatus("FAILED");
                    material.setPreprocessError("预处理入队失败，请重试");
                    materialMapper.updateById(material);
                }

                return new ImportLectureResult(material, subtitleImported, normalizedPerspective);
            } catch (IOException exception) {
                throw new VideoImportException("保存录播视频临时文件失败", exception);
            } catch (RuntimeException exception) {
                if (uploaded) {
                    storageProvider.deleteObject(objectKey);
                }
                throw exception;
            } finally {
                deleteQuietly(workDir);
            }
        });
    }

    private boolean tryImportSubtitle(CookieManager cookieManager, Material material, String phaseUrl) {
        try {
            String vttContent = client.downloadSubtitle(cookieManager, phaseUrl);
            List<AsrSegment> segments = WebVttParser.parse(vttContent);
            if (segments.isEmpty()) {
                LOGGER.warn("材料 {} 的学在吉大字幕解析为空，后续将自动回退语音转写", material.getId());
                return false;
            }
            videoTranscriptionService.saveImportedSegments(material.getId(), segments);
            Material refreshed = materialMapper.selectById(material.getId());
            if (refreshed != null && refreshed.getDurationSec() != null) {
                material.setDurationSec(refreshed.getDurationSec());
            }
            return true;
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 导入学在吉大字幕失败，后续将自动回退语音转写：{}", material.getId(), exception.getMessage());
            return false;
        }
    }

    private IlearnSessionView finishSsoAndPersist(Long userId, CookieManager cookieManager,
                                                  String casUsername, String casPassword) {
        IlearnSessionStore.StudentInfo info = client.completeIlearnSso(cookieManager, casUsername, casPassword);
        IlearnSessionStore.StoredSession stored = sessionStore.save(userId, info, cookieManager);
        return stored.toView();
    }

    private <T> T withSession(Long userId, Function<CookieManager, T> action) {
        IlearnSessionStore.StoredSession stored = sessionStore.load(userId)
                .orElseThrow(() -> new IlearnSessionExpiredException("尚未连接学在吉大或会话已过期，请重新登录"));
        CookieManager cookieManager = sessionStore.toCookieManager(stored.cookies());
        List<IlearnSessionStore.StoredCookie> beforeCookies = IlearnSessionStore.extractCookies(cookieManager);
        try {
            T result = action.apply(cookieManager);
            persistCookiesIfChanged(userId, stored, beforeCookies, cookieManager);
            return result;
        } catch (IlearnSessionExpiredException exception) {
            sessionStore.delete(userId);
            throw exception;
        }
    }

    private void persistCookiesIfChanged(Long userId, IlearnSessionStore.StoredSession stored,
                                         List<IlearnSessionStore.StoredCookie> beforeCookies,
                                         CookieManager cookieManager) {
        List<IlearnSessionStore.StoredCookie> afterCookies = IlearnSessionStore.extractCookies(cookieManager);
        if (!new HashSet<>(beforeCookies).equals(new HashSet<>(afterCookies))) {
            sessionStore.save(userId,
                    new IlearnSessionStore.StudentInfo(stored.studentName(), stored.studentNo(), stored.schoolName()),
                    cookieManager);
        }
    }

    private void requireLocalMode() {
        String deployMode = authConfigService.config().deployMode();
        if (!"local".equals(deployMode) && !"desktop".equals(deployMode)) {
            throw new VideoImportUnsupportedException("仅本地版支持学在吉大导入");
        }
    }

    private PendingChallenge requireValidChallenge(Long userId) {
        PendingChallenge challenge = validChallengeOrNull(userId);
        if (challenge == null) {
            throw new IlearnSessionExpiredException("二次认证会话已过期，请重新登录");
        }
        return challenge;
    }

    private PendingChallenge validChallengeOrNull(Long userId) {
        PendingChallenge challenge = pendingChallenges.get(userId);
        if (challenge == null) {
            return null;
        }
        if (clock.instant().isAfter(challenge.expiresAt())) {
            pendingChallenges.remove(userId, challenge);
            return null;
        }
        return challenge;
    }

    private void purgeExpiredQrLogins() {
        Instant now = clock.instant();
        Instant terminalThreshold = now.minus(QR_RESULT_RETENTION);
        pendingQrLogins.values().removeIf(pending -> {
            Instant terminalAt = pending.terminalAt();
            if (terminalAt != null) {
                return terminalAt.isBefore(terminalThreshold);
            }
            return now.isAfter(pending.expiresAt());
        });
    }

    private void clearUserQrLogins(Long userId) {
        if (userId == null) {
            return;
        }
        pendingQrLogins.values().removeIf(pending -> userId.equals(pending.userId()));
    }

    private static boolean isBlankOrNull(String value) {
        return value == null || value.isBlank();
    }

    static String normalizePerspective(String perspective) {
        if (perspective == null || perspective.isBlank()) {
            return "HDMI";
        }
        String normalized = perspective.strip().toUpperCase(Locale.ROOT);
        if ("HDMI".equals(normalized) || "TEACHER".equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("机位参数必须为 HDMI 或 TEACHER");
    }

    static String selectVideoUrl(List<String> videoUrls, String perspective) {
        if ("HDMI".equals(perspective) && videoUrls.size() > 1) {
            return videoUrls.get(1);
        }
        return videoUrls.get(0);
    }

    private static String chooseTitle(String requestedTitle, String metadataTitle, String resourceId) {
        String title = requestedTitle == null ? "" : requestedTitle.strip();
        if (title.isEmpty() && metadataTitle != null) {
            title = metadataTitle.strip();
        }
        if (title.isEmpty()) {
            title = "学在吉大录播 " + resourceId;
        }
        if (title.codePointCount(0, title.length()) <= MAX_TITLE_CODE_POINTS) {
            return title;
        }
        return title.substring(0, title.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS));
    }

    private static void deleteQuietly(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            FileSystemUtils.deleteRecursively(directory);
        } catch (IOException exception) {
            LOGGER.warn("清理学在吉大导入临时目录 {} 失败", directory, exception);
        }
    }

    record PendingChallenge(
            CookieManager cookieManager,
            String lt,
            String execution,
            String eventId,
            Instant expiresAt
    ) {
    }

    static final class PendingQrLogin {

        private final String uuid;
        private final Long userId;
        private final CookieManager cookieManager;
        private final Instant expiresAt;
        private volatile QrLoginPollResult terminalResult;
        private volatile Instant terminalAt;

        PendingQrLogin(String uuid, Long userId, CookieManager cookieManager, Instant expiresAt) {
            this.uuid = uuid;
            this.userId = userId;
            this.cookieManager = cookieManager;
            this.expiresAt = expiresAt;
        }

        String uuid() {
            return uuid;
        }

        Long userId() {
            return userId;
        }

        CookieManager cookieManager() {
            return cookieManager;
        }

        Instant expiresAt() {
            return expiresAt;
        }

        QrLoginPollResult terminalResult() {
            return terminalResult;
        }

        Instant terminalAt() {
            return terminalAt;
        }

        void markTerminal(QrLoginPollResult result, Instant now) {
            this.terminalResult = result;
            this.terminalAt = now;
        }
    }
}
