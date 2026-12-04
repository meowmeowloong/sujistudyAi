package com.sujistudy.ilearn;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 导入任务速度上报：滑动窗口采样、指数平滑与闲置归零。 */
class IlearnImportJobTest {

    private static final long KB = 1024L;
    private static final long MB = 1024L * 1024L;
    private static final long MS = 1_000_000L;
    private static final long SECOND = 1_000_000_000L;

    private final AtomicLong nanos = new AtomicLong(0);

    @Test
    void speedIsZeroBeforeDownloadStarts() {
        IlearnImportJob job = newJob();

        assertThat(job.view().speedBytesPerSec()).isZero();
        assertThat(job.view().status()).isEqualTo("QUEUED");
    }

    @Test
    void earlyBurstDoesNotProduceInflatedSpeed() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");

        // 100 ms 内到账 1 MiB，按累计平均会算出 10 MiB/s；采样间隔未到，不报速度。
        nanos.addAndGet(100 * MS);
        job.addBytes(MB);

        assertThat(job.view().speedBytesPerSec()).isZero();
    }

    @Test
    void firstSampleAtThreeHundredMillisDoesNotJumpToCumulativeAverage() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");

        // 首个采样点：300 ms 内到账 300 KiB，真实速率 1 MiB/s，不该出现虚高。
        nanos.addAndGet(300 * MS);
        job.addBytes(300 * KB);

        assertThat(job.view().speedBytesPerSec()).isBetween(MB * 9 / 10, MB * 11 / 10);
    }

    @Test
    void steadyDownloadReportsRateCloseToRealThroughput() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");

        // 每 300 ms 到账 300 KiB，真实速率 1 MiB/s。
        for (int step = 0; step < 10; step++) {
            nanos.addAndGet(300 * MS);
            job.addBytes(300 * KB);
        }

        IlearnImportJob.ImportJobView view = job.view();
        assertThat(view.bytesDone()).isEqualTo(10 * 300 * KB);
        assertThat(view.speedBytesPerSec()).isBetween(MB * 9 / 10, MB * 11 / 10);
    }

    @Test
    void speedFallsToZeroAfterTwoIdleSeconds() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");
        nanos.addAndGet(300 * MS);
        job.addBytes(300 * KB);
        assertThat(job.view().speedBytesPerSec()).isPositive();

        // 闲置 1 秒仍在窗口内，速率保留。
        nanos.addAndGet(1 * SECOND);
        assertThat(job.view().speedBytesPerSec()).isPositive();

        // 闲置超过 2 秒归零，避免卡住时显示陈旧速度。
        nanos.addAndGet(1_100 * MS);
        assertThat(job.view().speedBytesPerSec()).isZero();
    }

    @Test
    void smoothingDampensSuddenDropInsteadOfCollapsing() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");

        // 先稳定在 1 MiB/s。
        for (int step = 0; step < 6; step++) {
            nanos.addAndGet(300 * MS);
            job.addBytes(300 * KB);
        }
        long steady = job.view().speedBytesPerSec();
        assertThat(steady).isPositive();

        // 突然降到 100 KiB/s，指数平滑让新速率落在新值与旧值之间，不会一步归零。
        nanos.addAndGet(300 * MS);
        job.addBytes(30 * KB);
        long afterDrop = job.view().speedBytesPerSec();

        assertThat(afterDrop).isPositive();
        assertThat(afterDrop).isLessThan(steady);
        assertThat(afterDrop).isGreaterThan(30 * KB * 1_000_000_000L / (300 * MS));
    }

    @Test
    void finishedDownloadKeepsLastRateInsteadOfDriftingToZero() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");
        for (int step = 0; step < 6; step++) {
            nanos.addAndGet(300 * MS);
            job.addBytes(300 * KB);
        }
        long beforeFinish = job.view().speedBytesPerSec();
        job.markFinalizing();

        // 进入收尾后不管过多久，都保留下载期的速率，不因闲置判断归零。
        nanos.addAndGet(30 * SECOND);
        assertThat(job.view().speedBytesPerSec()).isEqualTo(beforeFinish);
    }

    @Test
    void bytesDoneAccumulatesExactly() {
        IlearnImportJob job = newJob();
        job.markDownloading("正在下载录播视频");
        job.setTotal(5 * MB);

        job.addBytes(MB);
        job.addBytes(2 * MB);

        assertThat(job.view().bytesDone()).isEqualTo(3 * MB);
        assertThat(job.view().bytesTotal()).isEqualTo(5 * MB);
    }

    private IlearnImportJob newJob() {
        return new IlearnImportJob("job-1", 7L, nanos::get);
    }
}
