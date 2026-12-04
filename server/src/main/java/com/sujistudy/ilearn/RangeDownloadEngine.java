package com.sujistudy.ilearn;

import com.sujistudy.storage.StorageProvider;
import com.sujistudy.videoimport.VideoImportException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Range 并发分段下载并边下边传：每个分段下载完成后立即作为一个分片写入存储，
 * 全部成功后合并；任何失败都会放弃上传会话，不留脏分片。
 */
class RangeDownloadEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(RangeDownloadEngine.class);

    static final int DEFAULT_SEGMENT_MB = 8;
    static final int MIN_SEGMENT_MB = 5;
    static final int MAX_SEGMENT_MB = 64;
    static final int DEFAULT_CONCURRENCY = 8;
    static final int MAX_CONCURRENCY = 32;
    static final int MAX_ATTEMPTS = 3;
    private static final String CONTENT_TYPE = "video/mp4";

    interface Progress {
        void total(long totalBytes);

        void add(long bytes);
    }

    private final StorageProvider storage;
    private final long segmentBytes;
    private final int concurrency;
    private final long retryBackoffMs;

    RangeDownloadEngine(StorageProvider storage, long segmentBytes, int concurrency, long retryBackoffMs) {
        this.storage = storage;
        this.segmentBytes = Math.max(1, segmentBytes);
        this.concurrency = Math.max(1, concurrency);
        this.retryBackoffMs = Math.max(0, retryBackoffMs);
    }

    static RangeDownloadEngine fromEnvironment(StorageProvider storage) {
        int segmentMb = clamp(readInt("SUJISTUDY_ILEARN_SEGMENT_MB", DEFAULT_SEGMENT_MB), MIN_SEGMENT_MB, MAX_SEGMENT_MB);
        int concurrency = clamp(readInt("SUJISTUDY_ILEARN_DOWNLOAD_CONCURRENCY", DEFAULT_CONCURRENCY), 1, MAX_CONCURRENCY);
        return new RangeDownloadEngine(storage, segmentMb * 1024L * 1024L, concurrency, 500L);
    }

    long segmentBytes() {
        return segmentBytes;
    }

    int concurrency() {
        return concurrency;
    }

    /** 下载 probe 指向的整个文件并写入 objectKey，返回总字节数。 */
    long downloadAndUpload(IlearnClient client, CookieManager cookies, IlearnClient.VideoProbe probe,
                           String objectKey, Progress progress) {
        long total = probe.totalBytes();
        if (total <= 0 || total > IlearnClient.MAX_VIDEO_BYTES) {
            throw new VideoImportException("视频大小无效或超过 4GB 上限，无法导入");
        }
        progress.total(total);
        int segments = (int) ((total + segmentBytes - 1) / segmentBytes);
        if (segments == 1) {
            return putSingleObject(client, cookies, probe, objectKey, total, progress);
        }

        String uploadId = storage.initMultipart(objectKey);
        AtomicInteger next = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        int workers = Math.min(concurrency, segments);
        ExecutorService pool = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "ilearn-range-download");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (int i = 0; i < workers; i++) {
                pool.execute(() -> runWorker(client, cookies, probe, uploadId, total, segments, next, failure, progress));
            }
            pool.shutdown();
            boolean finished;
            try {
                finished = pool.awaitTermination(2, TimeUnit.HOURS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                failure.compareAndSet(null, new VideoImportException("视频下载被中断", exception));
                finished = false;
            }
            if (!finished) {
                failure.compareAndSet(null, new VideoImportException("视频下载超时"));
            }
        } finally {
            pool.shutdownNow();
        }

        Throwable error = failure.get();
        if (error == null) {
            try {
                storage.complete(uploadId, objectKey, segments);
                return total;
            } catch (RuntimeException exception) {
                error = exception;
            }
        }
        abortQuietly(uploadId);
        storage.deleteObject(objectKey);
        if (error instanceof RuntimeException runtime) {
            throw runtime;
        }
        throw new VideoImportException("下载录播视频失败：" + error.getMessage(), error);
    }

    private void runWorker(IlearnClient client, CookieManager cookies, IlearnClient.VideoProbe probe,
                           String uploadId, long total, int segments, AtomicInteger next,
                           AtomicReference<Throwable> failure, Progress progress) {
        try {
            while (failure.get() == null) {
                int index = next.getAndIncrement();
                if (index >= segments) {
                    return;
                }
                long start = index * segmentBytes;
                long end = Math.min(total, start + segmentBytes) - 1;
                int partNo = index + 1;
                long expected = end - start + 1;
                withRetry(() -> {
                    downloadPart(client, cookies, probe, uploadId, partNo, start, end, expected, progress);
                    return null;
                });
            }
        } catch (Throwable throwable) {
            failure.compareAndSet(null, throwable);
        }
    }

    /** 单次分段尝试：流式写入分片，失败时回滚已计入的进度，避免重试后重复计数。 */
    private void downloadPart(IlearnClient client, CookieManager cookies, IlearnClient.VideoProbe probe,
                              String uploadId, int partNo, long start, long end, long expected, Progress progress) {
        AtomicLong reported = new AtomicLong();
        try (IlearnClient.RangeStream stream = client.fetchVideoRange(cookies, probe.uri(), start, end, bytes -> {
            reported.addAndGet(bytes);
            progress.add(bytes);
        })) {
            storage.uploadPart(uploadId, partNo, stream, expected, CONTENT_TYPE);
            stream.verifyComplete();
        } catch (IOException exception) {
            rollback(progress, reported);
            throw new VideoImportException("下载录播视频分段失败：" + exception.getMessage(), exception);
        } catch (RuntimeException exception) {
            rollback(progress, reported);
            throw exception;
        }
    }

    /** 单段文件直接落对象，同样流式上传并按读取增量上报进度。 */
    private long putSingleObject(IlearnClient client, CookieManager cookies, IlearnClient.VideoProbe probe,
                                 String objectKey, long total, Progress progress) {
        withRetry(() -> {
            AtomicLong reported = new AtomicLong();
            try (IlearnClient.RangeStream stream = client.fetchVideoRange(cookies, probe.uri(), 0, total - 1, bytes -> {
                reported.addAndGet(bytes);
                progress.add(bytes);
            })) {
                storage.putObject(objectKey, stream, total, CONTENT_TYPE);
                stream.verifyComplete();
            } catch (IOException exception) {
                rollback(progress, reported);
                throw new VideoImportException("下载录播视频失败：" + exception.getMessage(), exception);
            } catch (RuntimeException exception) {
                rollback(progress, reported);
                throw exception;
            }
            return null;
        });
        return total;
    }

    private static void rollback(Progress progress, AtomicLong reported) {
        long counted = reported.getAndSet(0);
        if (counted > 0) {
            progress.add(-counted);
        }
    }

    private <T> T withRetry(java.util.function.Supplier<T> action) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return action.get();
            } catch (IlearnSessionExpiredException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                last = exception;
                LOGGER.warn("学在吉大视频分段第 {}/{} 次尝试失败：{}", attempt, MAX_ATTEMPTS, exception.getMessage());
                if (attempt < MAX_ATTEMPTS && retryBackoffMs > 0) {
                    try {
                        Thread.sleep(retryBackoffMs * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new VideoImportException("视频下载被中断", interrupted);
                    }
                }
            }
        }
        throw last;
    }

    private void abortQuietly(String uploadId) {
        try {
            storage.abortMultipart(uploadId);
        } catch (RuntimeException exception) {
            LOGGER.warn("放弃学在吉大分片上传会话 {} 失败", uploadId, exception);
        }
    }

    private static int readInt(String name, int fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            value = System.getProperty(name);
        }
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
