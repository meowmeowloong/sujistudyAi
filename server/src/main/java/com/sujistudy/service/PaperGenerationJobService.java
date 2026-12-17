package com.sujistudy.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.PaperGenerationJob;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.mapper.PaperGenerationJobMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.PaperService.PaperPair;
import com.sujistudy.service.PaperService.Stage;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class PaperGenerationJobService {
    private static final Logger LOGGER = LoggerFactory.getLogger(PaperGenerationJobService.class);
    private static final Duration RETENTION = Duration.ofMinutes(10);
    private static final int HISTORY_SIZE = 5;
    private static final int POOL_SIZE = 2;
    private static final int QUEUE_CAPACITY = 16;
    private static final long DEFAULT_ESTIMATE_MS = 75_000L;
    private static final long MIN_ESTIMATE_MS = 20_000L;
    private static final long MAX_ESTIMATE_MS = 300_000L;
    private static final String ORPHAN_ERROR = "服务重启，生成任务已中断，请重新提交";

    private final PaperService paperService;
    private final ChatModelFactory models;
    private final RedisLock redisLock;
    private final PaperGenerationJobMapper jobMapper;
    private final Clock clock;
    private final ExecutorService workers;
    private final ObjectMapper json = new ObjectMapper();
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ArrayDeque<Long>> successfulDurations = new ConcurrentHashMap<>();

    public PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock) {
        this(paperService, models, redisLock, null, Clock.systemUTC(), defaultWorkers());
    }

    @Autowired
    public PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock,
                                     PaperGenerationJobMapper jobMapper) {
        this(paperService, models, redisLock, jobMapper, Clock.systemUTC(), defaultWorkers());
    }

    PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock,
                              Clock clock, ExecutorService workers) {
        this(paperService, models, redisLock, null, clock, workers);
    }

    PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock,
                              PaperGenerationJobMapper jobMapper, Clock clock, ExecutorService workers) {
        this.paperService = paperService;
        this.models = models;
        this.redisLock = redisLock;
        this.jobMapper = jobMapper;
        this.clock = clock;
        this.workers = workers;
    }

    private static ExecutorService defaultWorkers() {
        CustomizableThreadFactory factory = new CustomizableThreadFactory("paper-generation-");
        factory.setDaemon(true);
        return new ThreadPoolExecutor(POOL_SIZE, POOL_SIZE, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    public StartResult start(String runId, Long userId, boolean ownKeyRequired, String description) {
        Instant now = clock.instant();
        removeExpired(now);
        String jobId = UUID.randomUUID().toString();
        long estimate = estimatedMs(userId);
        var initial = new JobState(Status.RUNNING, Stage.PREPARING, 5, null, null, null);
        var job = new Job(jobId, runId, userId, now, estimate, new AtomicReference<>(initial));
        if (jobMapper != null) {
            try {
                jobMapper.insert(initialRow(job, now));
            } catch (RuntimeException exception) {
                throw new IllegalStateException("生成任务创建失败，请稍后重试", exception);
            }
        }
        jobs.put(jobId, job);
        try {
            workers.execute(() -> generate(job, ownKeyRequired, description));
        } catch (RejectedExecutionException exception) {
            jobs.remove(jobId, job);
            deleteRowQuietly(jobId);
            String message = workers.isShutdown() ? "生成服务已停止，请稍后重试" : "当前生成任务较多，请稍后再试";
            throw new IllegalStateException(message, exception);
        }
        return new StartResult(job.jobId(), estimate);
    }

    public JobView get(String runId, Long userId, String jobId) {
        Instant now = clock.instant();
        removeExpired(now);
        Job job = jobs.get(jobId);
        if (job != null && job.runId().equals(runId) && job.userId().equals(userId)) {
            JobState state = job.state().get();
            Instant end = state.finishedAt() == null ? now : state.finishedAt();
            long elapsed = elapsedMs(job, end);
            // 生成题目是一次阻塞调用，期间拿不到中间反馈。在 25 到 85 之间按已用时间
            // 插值，让进度条真实推进；服务上报 85（模型返回）后不再插值，避免把 85 降回去。
            int percent = state.status() == Status.RUNNING && state.stage() == Stage.GENERATING
                    && state.percent() < 85
                    ? Math.max(state.percent(), interpolateGenerating(elapsed, job.estimatedMs()))
                    : state.percent();
            return new JobView(state.status(), state.stage(), percent, elapsed,
                    job.estimatedMs(), state.error(), state.papers());
        }
        JobView restored = restoreFromDatabase(runId, userId, jobId, now);
        if (restored != null) {
            return restored;
        }
        throw new MaterialNotFoundException("生成任务不存在");
    }

    private JobView restoreFromDatabase(String runId, Long userId, String jobId, Instant now) {
        if (jobMapper == null || jobId == null) {
            return null;
        }
        PaperGenerationJob row = jobMapper.selectById(jobId);
        if (row == null || !runId.equals(row.getRunId()) || !userId.equals(row.getUserId())) {
            return null;
        }
        Status status = parseStatus(row.getStatus());
        Stage stage = parseStage(row.getStage());
        int percent = row.getPercent() == null ? 0 : row.getPercent();
        long estimatedMs = row.getEstimatedMs() == null ? DEFAULT_ESTIMATE_MS : row.getEstimatedMs();
        String error = row.getErrorMessage();
        PaperPair papers = readPapers(row.getResultJson());
        Instant createdAt = row.getCreatedAt() == null ? now
                : row.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant();
        Instant finishedAt = row.getFinishedAt() == null ? null
                : row.getFinishedAt().atZone(ZoneId.systemDefault()).toInstant();
        if (status == Status.RUNNING) {
            // 内存未命中说明工作线程已不再跟踪该任务，按重启孤儿任务收敛为失败。
            status = Status.FAILED;
            error = ORPHAN_ERROR;
            papers = null;
            finishedAt = now;
            row.setStatus(Status.FAILED.name());
            row.setErrorMessage(error);
            row.setFinishedAt(localTime(now));
            row.setUpdatedAt(localTime(now));
            try {
                jobMapper.updateById(row);
            } catch (RuntimeException exception) {
                LOGGER.warn("收敛孤儿模拟卷生成任务失败，任务 {}，异常类型 {}", jobId,
                        exception.getClass().getSimpleName());
            }
        }
        Instant end = finishedAt == null ? now : finishedAt;
        long elapsed = Math.max(0, Duration.between(createdAt, end).toMillis());
        return new JobView(status, stage, percent, elapsed, estimatedMs, error, papers);
    }

    private static int interpolateGenerating(long elapsedMs, long estimatedMs) {
        if (estimatedMs <= 0) {
            return 25;
        }
        double ratio = Math.min(1d, (double) elapsedMs / estimatedMs);
        return Math.min(85, 25 + (int) Math.floor(ratio * 60));
    }

    private void generate(Job job, boolean ownKeyRequired, String description) {
        UserContext.set(job.userId(), ownKeyRequired);
        try {
            var lease = redisLock.tryAcquire(job.runId());
            if (lease.isEmpty()) {
                fail(job, "正在生成模拟卷，请稍候");
                return;
            }

            PaperPair papers;
            try (var acquired = lease.get()) {
                papers = models.withCurrent(ownKeyRequired, () -> paperService.generate(job.runId(), description,
                        (stage, percent) -> updateState(job,
                                new JobState(Status.RUNNING, stage, percent, null, null, null))));
            }
            Instant finishedAt = clock.instant();
            recordDuration(job.userId(), elapsedMs(job, finishedAt));
            updateState(job, new JobState(Status.DONE, Stage.DONE, 100, finishedAt, null, papers));
        } catch (RuntimeException exception) {
            fail(job, exception.getMessage());
        } finally {
            UserContext.clear();
        }
    }

    private void fail(Job job, String error) {
        JobState current = job.state().get();
        String message = error == null || error.isBlank() ? "生成失败" : error;
        updateState(job, new JobState(Status.FAILED, current.stage(), current.percent(), clock.instant(), message, null));
    }

    private void updateState(Job job, JobState state) {
        job.state().set(state);
        persistState(job, state);
    }

    private PaperGenerationJob initialRow(Job job, Instant now) {
        PaperGenerationJob row = new PaperGenerationJob();
        row.setJobId(job.jobId());
        row.setRunId(job.runId());
        row.setUserId(job.userId());
        row.setStatus(Status.RUNNING.name());
        row.setStage(Stage.PREPARING.name());
        row.setPercent(5);
        row.setEstimatedMs(job.estimatedMs());
        row.setCreatedAt(localTime(now));
        row.setUpdatedAt(localTime(now));
        return row;
    }

    private void persistState(Job job, JobState state) {
        if (jobMapper == null) {
            return;
        }
        try {
            PaperGenerationJob row = new PaperGenerationJob();
            row.setJobId(job.jobId());
            row.setStatus(state.status().name());
            row.setStage(state.stage().name());
            row.setPercent(state.percent());
            row.setUpdatedAt(localTime(clock.instant()));
            if (state.finishedAt() != null) {
                row.setFinishedAt(localTime(state.finishedAt()));
            }
            if (state.status() == Status.FAILED) {
                row.setErrorMessage(state.error());
            }
            if (state.status() == Status.DONE && state.papers() != null) {
                row.setResultJson(writeJson(state.papers()));
            }
            jobMapper.updateById(row);
        } catch (RuntimeException exception) {
            LOGGER.warn("持久化模拟卷生成任务状态失败，任务 {}，异常类型 {}", job.jobId(),
                    exception.getClass().getSimpleName());
        }
    }

    private void deleteRowQuietly(String jobId) {
        if (jobMapper == null) {
            return;
        }
        try {
            jobMapper.deleteById(jobId);
        } catch (RuntimeException exception) {
            LOGGER.debug("清理未受理生成任务记录失败，任务 {}，异常类型 {}", jobId,
                    exception.getClass().getSimpleName());
        }
    }

    private String writeJson(PaperPair papers) {
        try {
            return json.writeValueAsString(papers);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private PaperPair readPapers(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            return json.readValue(stored, PaperPair.class);
        } catch (JsonProcessingException exception) {
            LOGGER.debug("读取模拟卷生成结果失败");
            return null;
        }
    }

    private static Status parseStatus(String stored) {
        try {
            return stored == null ? Status.FAILED : Status.valueOf(stored);
        } catch (IllegalArgumentException exception) {
            return Status.FAILED;
        }
    }

    private static Stage parseStage(String stored) {
        try {
            return stored == null ? Stage.PREPARING : Stage.valueOf(stored);
        } catch (IllegalArgumentException exception) {
            return Stage.PREPARING;
        }
    }

    private static LocalDateTime localTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private void removeExpired(Instant now) {
        Instant cutoff = now.minus(RETENTION);
        jobs.values().removeIf(job -> {
            Instant finishedAt = job.state().get().finishedAt();
            return finishedAt != null && !finishedAt.isAfter(cutoff);
        });
    }

    private static long elapsedMs(Job job, Instant end) {
        return Math.max(0, Duration.between(job.createdAt(), end).toMillis());
    }

    private void recordDuration(Long userId, long elapsedMs) {
        successfulDurations.compute(userId, (ignored, previous) -> {
            // 查询可能持有旧队列，发布后只读取。
            var samples = previous == null ? new ArrayDeque<Long>(HISTORY_SIZE) : new ArrayDeque<>(previous);
            if (samples.size() == HISTORY_SIZE) {
                samples.removeFirst();
            }
            samples.addLast(elapsedMs);
            return samples;
        });
    }

    private long estimatedMs(Long userId) {
        var samples = successfulDurations.get(userId);
        if (samples == null) {
            return DEFAULT_ESTIMATE_MS;
        }
        long[] sorted = samples.stream().mapToLong(Long::longValue).sorted().toArray();
        long lower = sorted[(sorted.length - 1) / 2];
        long upper = sorted[sorted.length / 2];
        long median = lower + (upper - lower) / 2;
        return Math.max(MIN_ESTIMATE_MS, Math.min(MAX_ESTIMATE_MS, median));
    }

    @PreDestroy
    public void shutdown() {
        workers.shutdownNow();
    }

    private record Job(String jobId, String runId, Long userId, Instant createdAt, long estimatedMs,
                       AtomicReference<JobState> state) {
    }

    private record JobState(Status status, Stage stage, int percent, Instant finishedAt, String error, PaperPair papers) {
    }

    public enum Status { RUNNING, DONE, FAILED }

    public record StartResult(String jobId, long estimatedMs) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record JobView(Status status, Stage stage, int percent, long elapsedMs, long estimatedMs,
                          String error, PaperPair papers) {}
}
