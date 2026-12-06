package com.sujistudy.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.PaperService.PaperPair;
import com.sujistudy.service.PaperService.Stage;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class PaperGenerationJobService {
    private static final Duration RETENTION = Duration.ofMinutes(10);
    private static final int HISTORY_SIZE = 5;
    private static final long DEFAULT_ESTIMATE_MS = 75_000L;
    private static final long MIN_ESTIMATE_MS = 20_000L;
    private static final long MAX_ESTIMATE_MS = 300_000L;

    private final PaperService paperService;
    private final ChatModelFactory models;
    private final RedisLock redisLock;
    private final Clock clock;
    private final ExecutorService workers;
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ArrayDeque<Long>> successfulDurations = new ConcurrentHashMap<>();

    @Autowired
    public PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock) {
        this(paperService, models, redisLock, Clock.systemUTC(),
                Executors.newFixedThreadPool(2, new CustomizableThreadFactory("paper-generation-")));
    }

    PaperGenerationJobService(PaperService paperService, ChatModelFactory models, RedisLock redisLock,
                              Clock clock, ExecutorService workers) {
        this.paperService = paperService;
        this.models = models;
        this.redisLock = redisLock;
        this.clock = clock;
        this.workers = workers;
    }

    public StartResult start(String runId, Long userId, boolean ownKeyRequired, String description) {
        Instant now = clock.instant();
        removeExpired(now);
        String jobId = UUID.randomUUID().toString();
        long estimate = estimatedMs(userId);
        var initial = new JobState(Status.RUNNING, Stage.PREPARING, 5, null, null, null);
        var job = new Job(jobId, runId, userId, now, estimate, new AtomicReference<>(initial));
        jobs.put(jobId, job);
        try {
            workers.execute(() -> generate(job, ownKeyRequired, description));
        } catch (RejectedExecutionException exception) {
            jobs.remove(jobId, job);
            throw new IllegalStateException("生成服务已停止，请稍后重试", exception);
        }
        return new StartResult(job.jobId(), estimate);
    }

    public JobView get(String runId, Long userId, String jobId) {
        Instant now = clock.instant();
        removeExpired(now);
        Job job = jobs.get(jobId);
        if (job == null || !job.runId().equals(runId) || !job.userId().equals(userId)) {
            throw new MaterialNotFoundException("生成任务不存在");
        }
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
                        (stage, percent) -> job.state().set(new JobState(Status.RUNNING, stage, percent, null, null, null))));
            }
            Instant finishedAt = clock.instant();
            recordDuration(job.userId(), elapsedMs(job, finishedAt));
            job.state().set(new JobState(Status.DONE, Stage.DONE, 100, finishedAt, null, papers));
        } catch (RuntimeException exception) {
            fail(job, exception.getMessage());
        } finally {
            UserContext.clear();
        }
    }

    private void fail(Job job, String error) {
        JobState current = job.state().get();
        String message = error == null || error.isBlank() ? "生成失败" : error;
        job.state().set(new JobState(Status.FAILED, current.stage(), current.percent(), clock.instant(), message, null));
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
                       AtomicReference<JobState> state) {}

    private record JobState(Status status, Stage stage, int percent, Instant finishedAt, String error, PaperPair papers) {}

    public enum Status { RUNNING, DONE, FAILED }

    public record StartResult(String jobId, long estimatedMs) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record JobView(Status status, Stage stage, int percent, long elapsedMs, long estimatedMs,
                          String error, PaperPair papers) {}
}
