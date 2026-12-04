package com.sujistudy.ilearn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.videoimport.VideoImportException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.sujistudy.ilearn.IlearnTestHttp.error;
import static com.sujistudy.ilearn.IlearnTestHttp.ipv4;
import static com.sujistudy.ilearn.IlearnTestHttp.partial;
import static com.sujistudy.ilearn.IlearnTestHttp.partialBody;
import static com.sujistudy.ilearn.IlearnTestHttp.range;
import static com.sujistudy.ilearn.IlearnTestHttp.sequentialBytes;
import static com.sujistudy.ilearn.IlearnTestHttp.stream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RangeDownloadEngineTest {

    private static final URI VIDEO_URI = URI.create("https://ilearnres.jlu.edu.cn/media/lecture.mp4");
    private static final String OBJECT_KEY = "materials" + "/import/range-test.mp4";

    private final HttpClient httpClient = mock(HttpClient.class);
    private final RecordingStorageProvider storage = new RecordingStorageProvider();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);

    private IlearnClient client;

    @BeforeEach
    void setUp() {
        client = new IlearnClient(httpClient, host -> new InetAddress[]{ipv4(93, 184, 216, 34)},
                objectMapper, Clock.systemUTC());
    }

    @Test
    void downloadsSegmentsConcurrentlyAndCompletesWithExactPartCount() throws Exception {
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });
        ProgressRecorder progress = new ProgressRecorder();

        long size = new RangeDownloadEngine(storage, 8, 4, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, progress);

        assertThat(size).isEqualTo(24);
        assertThat(storage.completedTotalParts).containsExactly(3);
        assertThat(storage.countCalls("initMultipart")).isEqualTo(1);
        assertThat(storage.countCalls("uploadPart")).isEqualTo(3);
        assertThat(storage.parts.keySet()).containsExactlyInAnyOrder(1, 2, 3);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
        assertThat(storage.abortedUploadIds).isEmpty();
        assertThat(storage.deletedObjectKeys).isEmpty();
        assertThat(progress.total).isEqualTo(24);
        assertThat(progress.done.get()).isEqualTo(24);
    }

    @Test
    void partNumbersAreContiguousAndEachPartCarriesItsOwnSliceInOrder() throws Exception {
        byte[] full = sequentialBytes(20);
        List<Long> requestedStarts = new ArrayList<>();
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            synchronized (requestedStarts) {
                requestedStarts.add(requested.start());
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder());

        assertThat(requestedStarts).containsExactlyInAnyOrder(0L, 8L, 16L);
        assertThat(storage.parts.get(1)).containsExactly(Arrays.copyOfRange(full, 0, 8));
        assertThat(storage.parts.get(2)).containsExactly(Arrays.copyOfRange(full, 8, 16));
        assertThat(storage.parts.get(3)).containsExactly(Arrays.copyOfRange(full, 16, 20));
        assertThat(storage.completedTotalParts).containsExactly(3);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
    }

    @Test
    void retriesSegmentThatFailsOnceWithServerError() throws Exception {
        byte[] full = sequentialBytes(24);
        Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            int attempt = attempts.computeIfAbsent(requested.start(), key -> new AtomicInteger()).incrementAndGet();
            if (requested.start() == 8L && attempt == 1) {
                return error(request.uri(), 500);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        long size = new RangeDownloadEngine(storage, 8, 2, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder());

        assertThat(size).isEqualTo(24);
        assertThat(attempts.get(8L).get()).isEqualTo(2);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
        assertThat(storage.completedTotalParts).containsExactly(3);
        assertThat(storage.abortedUploadIds).isEmpty();
        assertThat(storage.deletedObjectKeys).isEmpty();
    }

    @Test
    void permanentlyFailingSegmentAbortsUploadDeletesObjectAndNeverCompletes() throws Exception {
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 16L) {
                return error(request.uri(), 503);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 2, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("503");

        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.abortedUploadIds).containsExactly(RecordingStorageProvider.UPLOAD_ID);
        assertThat(storage.deletedObjectKeys).containsExactly(OBJECT_KEY);
        assertThat(storage.objects).doesNotContainKey(OBJECT_KEY);
        assertThat(storage.parts).isEmpty();
    }

    @Test
    void segmentWithTooFewBytesIsTreatedAsFailure() throws Exception {
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 8L) {
                // 声称返回 8-15，实际只给 3 个字节。
                return partialBody(request.uri(), new byte[]{1, 2, 3}, 8, 15, full.length);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("分段长度不符");

        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.abortedUploadIds).containsExactly(RecordingStorageProvider.UPLOAD_ID);
        assertThat(storage.deletedObjectKeys).containsExactly(OBJECT_KEY);
    }

    @Test
    void segmentWithTrailingExtraBytesIsTreatedAsFailure() throws Exception {
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 8L) {
                // 声称返回 8-15，实际给 9 个字节。
                return partialBody(request.uri(), new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9}, 8, 15, full.length);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("分段长度不符");
        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.deletedObjectKeys).containsExactly(OBJECT_KEY);
    }

    @Test
    void fileSmallerThanOneSegmentUsesSinglePutObject() throws Exception {
        byte[] full = sequentialBytes(6);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });
        ProgressRecorder progress = new ProgressRecorder();

        long size = new RangeDownloadEngine(storage, 8, 4, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, progress);

        assertThat(size).isEqualTo(6);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
        assertThat(storage.countCalls("initMultipart")).isZero();
        assertThat(storage.countCalls("uploadPart")).isZero();
        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(progress.done.get()).isEqualTo(6);
    }

    @Test
    void fileExactlyOneSegmentAlsoUsesSinglePutObject() throws Exception {
        byte[] full = sequentialBytes(8);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        new RangeDownloadEngine(storage, 8, 4, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder());

        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.abortedUploadIds).isEmpty();
    }

    @Test
    void rejectsUnknownOrOversizedTotalBeforeTouchingStorage() throws Exception {
        RangeDownloadEngine engine = new RangeDownloadEngine(storage, 8, 2, 0);

        assertThatThrownBy(() -> engine.downloadAndUpload(client, cookies,
                new IlearnClient.VideoProbe(VIDEO_URI, true, -1L, -1L), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class);
        assertThatThrownBy(() -> engine.downloadAndUpload(client, cookies,
                new IlearnClient.VideoProbe(VIDEO_URI, true, IlearnClient.MAX_VIDEO_BYTES + 1, -1L),
                OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("4GB");

        assertThat(storage.calls).isEmpty();
    }

    @Test
    void parseContentRangeTotalHandlesKnownAndMalformedValues() {
        assertThat(IlearnClient.parseContentRangeTotal("bytes 0-0/12345")).isEqualTo(12345L);
        assertThat(IlearnClient.parseContentRangeTotal("bytes 100-199/2048")).isEqualTo(2048L);
        assertThat(IlearnClient.parseContentRangeTotal("bytes 0-0/*")).isEqualTo(-1L);
        assertThat(IlearnClient.parseContentRangeTotal("")).isEqualTo(-1L);
        assertThat(IlearnClient.parseContentRangeTotal("bytes 0-0")).isEqualTo(-1L);
        assertThat(IlearnClient.parseContentRangeTotal("bytes 0-0/abc")).isEqualTo(-1L);
        assertThat(IlearnClient.parseContentRangeTotal(null)).isEqualTo(-1L);
    }

    @Test
    void probeReportsRangeSupportOnlyForPartialResponseWithTotal() throws Exception {
        IlearnTestHttp.stub(httpClient, request -> stream(request.uri(), 206, Map.of(
                "content-type", List.of("video/mp4"),
                "content-range", List.of("bytes 0-0/4096"),
                "content-length", List.of("1")), new byte[]{0}));

        IlearnClient.VideoProbe ranged = client.probeVideo(cookies, VIDEO_URI.toString());
        assertThat(ranged.rangeSupported()).isTrue();
        assertThat(ranged.totalBytes()).isEqualTo(4096);
        assertThat(ranged.contentLength()).isEqualTo(4096);

        IlearnTestHttp.stub(httpClient, request -> stream(request.uri(), 200, Map.of(
                "content-type", List.of("video/mp4"),
                "content-length", List.of("2048")), sequentialBytes(2048)));

        IlearnClient.VideoProbe plain = client.probeVideo(cookies, VIDEO_URI.toString());
        assertThat(plain.rangeSupported()).isFalse();
        assertThat(plain.totalBytes()).isEqualTo(-1L);
        assertThat(plain.contentLength()).isEqualTo(2048);
    }

    @Test
    void noPartIsWrittenAfterAbortSoCleanupLeavesNothingBehind() throws Exception {
        byte[] full = sequentialBytes(24);
        CountDownLatch failingSegmentStarted = new CountDownLatch(1);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 8L) {
                failingSegmentStarted.countDown();
                return error(request.uri(), 500);
            }
            if (requested.start() == 16L) {
                // 慢分段：等失败分段确定失败后再返回，验证中止后不再落盘。
                try {
                    failingSegmentStarted.await(2, TimeUnit.SECONDS);
                    Thread.sleep(120);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 3, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class);

        assertThat(storage.completedTotalParts).isEmpty();
        int abortIndex = storage.lastCallIndex("abortMultipart");
        assertThat(abortIndex).isGreaterThanOrEqualTo(0);
        // 中止之后不得再出现分片写入，否则会留下清理不掉的分片对象。
        assertThat(storage.lastCallIndex("uploadPart")).isLessThan(abortIndex);
        assertThat(storage.parts).isEmpty();
        assertThat(storage.objects).doesNotContainKey(OBJECT_KEY);
    }

    @Test
    void sessionExpiryInsideSegmentIsNotRetried() throws Exception {
        byte[] full = sequentialBytes(16);
        AtomicInteger segmentAttempts = new AtomicInteger();
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 8L) {
                segmentAttempts.incrementAndGet();
                // 吉大主机返回 401 时判定会话过期，不重试。
                return error(request.uri(), 401);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(IlearnSessionExpiredException.class);

        assertThat(segmentAttempts.get()).isEqualTo(1);
        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.abortedUploadIds).containsExactly(RecordingStorageProvider.UPLOAD_ID);
        assertThat(storage.deletedObjectKeys).containsExactly(OBJECT_KEY);
    }

    @Test
    void progressAccumulatesWhileStreamingInsteadOfJumpingPerSegment() throws Exception {
        // 24 字节分 3 段：每次 read 只给 2 字节，进度应出现多次小额增量，而非 3 次整段跃迁。
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            // 每段分 2 字节到达，进度应连续推进而不是按 8 MiB 整段跳变。
            return IlearnTestHttp.partialChunked(request.uri(), full, requested.start(), requested.end(),
                    full.length, 2);
        });
        ProgressRecorder progress = new ProgressRecorder();

        new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, progress);

        assertThat(progress.total).isEqualTo(24);
        assertThat(progress.done.get()).isEqualTo(24);
        // 单并发下每段 8 字节、每次只到 2 字节，回调次数应明显多于段数。
        assertThat(progress.increments).hasSizeGreaterThanOrEqualTo(12);
        assertThat(progress.increments).allSatisfy(delta -> assertThat(delta).isLessThanOrEqualTo(2L));
        assertThat(progress.increments.stream().mapToLong(Long::longValue).sum()).isEqualTo(24L);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
    }

    @Test
    void singleObjectPathAlsoStreamsAndReportsIncrementalProgress() throws Exception {
        byte[] full = sequentialBytes(6);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });
        ProgressRecorder progress = new ProgressRecorder();

        new RangeDownloadEngine(storage, 8, 4, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, progress);

        assertThat(progress.done.get()).isEqualTo(6);
        assertThat(progress.increments).isNotEmpty();
        assertThat(progress.increments.stream().mapToLong(Long::longValue).sum()).isEqualTo(6L);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
    }

    @Test
    void retriedSegmentDoesNotDoubleCountProgress() throws Exception {
        byte[] full = sequentialBytes(24);
        Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            int attempt = attempts.computeIfAbsent(requested.start(), key -> new AtomicInteger()).incrementAndGet();
            if (requested.start() == 8L && attempt == 1) {
                // 首次只回一半字节就结束，触发「长度不符」重试；已上报的增量必须被回滚。
                return partialBody(request.uri(), new byte[]{1, 2, 3, 4}, 8, 15, full.length);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });
        ProgressRecorder progress = new ProgressRecorder();

        long size = new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, progress);

        assertThat(size).isEqualTo(24);
        assertThat(attempts.get(8L).get()).isEqualTo(2);
        // 失败尝试的 4 字节必须回滚，最终恰好等于总字节，不重复计数。
        assertThat(progress.done.get()).isEqualTo(24);
        assertThat(storage.objects.get(OBJECT_KEY)).containsExactly(full);
    }

    @Test
    void segmentThatEndsShortDuringUploadFailsAndCleansUp() throws Exception {
        byte[] full = sequentialBytes(24);
        IlearnTestHttp.stub(httpClient, request -> {
            IlearnTestHttp.ByteRange requested = range(request);
            if (requested.start() == 16L) {
                return partialBody(request.uri(), new byte[]{1, 2, 3}, 16, 23, full.length);
            }
            return partial(request.uri(), full, requested.start(), requested.end(), full.length);
        });

        assertThatThrownBy(() -> new RangeDownloadEngine(storage, 8, 1, 0)
                .downloadAndUpload(client, cookies, probe(full.length), OBJECT_KEY, new ProgressRecorder()))
                .isInstanceOf(VideoImportException.class)
                .hasMessageContaining("分段长度不符");

        assertThat(storage.completedTotalParts).isEmpty();
        assertThat(storage.abortedUploadIds).containsExactly(RecordingStorageProvider.UPLOAD_ID);
        assertThat(storage.deletedObjectKeys).containsExactly(OBJECT_KEY);
    }

    private static IlearnClient.VideoProbe probe(long total) {
        return new IlearnClient.VideoProbe(VIDEO_URI, true, total, total);
    }

    static final class ProgressRecorder implements RangeDownloadEngine.Progress {

        final List<Long> increments = new CopyOnWriteArrayList<>();
        volatile long total = -1;
        final AtomicLong done = new AtomicLong();

        @Override
        public void total(long totalBytes) {
            total = totalBytes;
        }

        @Override
        public void add(long bytes) {
            increments.add(bytes);
            done.addAndGet(bytes);
        }
    }
}
