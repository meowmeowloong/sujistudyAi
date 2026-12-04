package com.sujistudy.ilearn;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.function.LongSupplier;

/** 后台导入任务，字段由工作线程写入，由查询线程读取。 */
public class IlearnImportJob {

    public enum Status { QUEUED, DOWNLOADING, FINALIZING, DONE, FAILED }

    /** 采样间隔下限，避免高频回调把速率算成噪声。 */
    static final long SAMPLE_INTERVAL_NANOS = 300_000_000L;
    /** 超过这个时长没有新字节就把速率归零，避免卡住时仍显示旧速度。 */
    static final long IDLE_RESET_NANOS = 2_000_000_000L;
    /** 指数平滑权重：新采样占比。 */
    static final double SMOOTHING_WEIGHT = 0.6D;

    private final String id;
    private final Long userId;
    private final LongSupplier nanoClock;
    private volatile Status status = Status.QUEUED;
    private volatile long bytesDone;
    private volatile long bytesTotal;
    private volatile long downloadStartNanos;
    private volatile long downloadEndNanos;
    private volatile String message = "排队中";
    private volatile ImportResultView result;
    private volatile String errorCode;
    private volatile Instant finishedAt;

    // 滑动窗口采样：上次采样时刻与当时字节数，由 synchronized 方法维护。
    private long lastSampleNanos;
    private long lastSampleBytes;
    private long lastByteNanos;
    private double smoothedSpeed;
    // 用显式标志位判断阶段，不用时间戳是否为 0，避免假时钟从 0 起算时误判。
    private volatile boolean downloadStarted;
    private volatile boolean downloadFinished;

    IlearnImportJob(String id, Long userId) {
        this(id, userId, System::nanoTime);
    }

    IlearnImportJob(String id, Long userId, LongSupplier nanoClock) {
        this.id = id;
        this.userId = userId;
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
    }

    String id() {
        return id;
    }

    Long userId() {
        return userId;
    }

    Status status() {
        return status;
    }

    Instant finishedAt() {
        return finishedAt;
    }

    void markDownloading(String text) {
        long now = nanoClock.getAsLong();
        downloadStartNanos = now;
        synchronized (this) {
            lastSampleNanos = now;
            lastSampleBytes = bytesDone;
            lastByteNanos = now;
            smoothedSpeed = 0D;
        }
        downloadStarted = true;
        message = text;
        status = Status.DOWNLOADING;
    }

    void setTotal(long total) {
        bytesTotal = total;
    }

    synchronized void addBytes(long delta) {
        bytesDone += delta;
        long now = nanoClock.getAsLong();
        if (delta > 0) {
            lastByteNanos = now;
        }
        long elapsed = now - lastSampleNanos;
        if (elapsed >= SAMPLE_INTERVAL_NANOS) {
            long sampled = bytesDone - lastSampleBytes;
            double instant = sampled * 1_000_000_000.0 / elapsed;
            smoothedSpeed = smoothedSpeed == 0D
                    ? instant
                    : smoothedSpeed * (1 - SMOOTHING_WEIGHT) + instant * SMOOTHING_WEIGHT;
            lastSampleNanos = now;
            lastSampleBytes = bytesDone;
        }
    }

    void markFinalizing() {
        downloadEndNanos = nanoClock.getAsLong();
        downloadFinished = true;
        message = "正在创建材料并加入处理队列";
        status = Status.FINALIZING;
    }

    void markDone(ImportResultView value, Instant now) {
        result = value;
        message = "导入完成";
        finishedAt = now;
        status = Status.DONE;
    }

    void markFailed(String code, String text, Instant now) {
        errorCode = code;
        message = text;
        finishedAt = now;
        if (!downloadFinished) {
            downloadEndNanos = nanoClock.getAsLong();
            downloadFinished = true;
        }
        status = Status.FAILED;
    }

    ImportJobView view() {
        long speed = currentSpeed();
        return new ImportJobView(id, status.name(), bytesDone, bytesTotal, speed, message, result, errorCode);
    }

    /** 下载中返回滑动窗口速率；已结束返回结束时刻的速率；闲置超过 2 秒归零。 */
    private synchronized long currentSpeed() {
        if (!downloadStarted) {
            return 0L;
        }
        if (!downloadFinished && nanoClock.getAsLong() - lastByteNanos >= IDLE_RESET_NANOS) {
            return 0L;
        }
        return smoothedSpeed <= 0D ? 0L : Math.round(smoothedSpeed);
    }

    public record ImportResultView(Long materialId, boolean subtitleImported, String perspective) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ImportJobView(String jobId, String status, long bytesDone, long bytesTotal, long speedBytesPerSec,
                         String message, ImportResultView result, String errorCode) {
    }
}
