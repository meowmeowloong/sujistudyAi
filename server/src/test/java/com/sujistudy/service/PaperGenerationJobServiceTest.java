package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PaperGenerationJob;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PaperGenerationJobMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PaperGenerationJobServiceTest {
    private static final String RUN_ID = "run-1";
    private static final Long USER_ID = 7L;
    private static final PaperService.PaperPair PAPERS = new PaperService.PaperPair(
            new PaperService.PaperView(1L, null, "ANSWER", List.of()),
            new PaperService.PaperView(2L, null, "BLANK", List.of()));

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-06T00:00:00Z"));
    private final Clock clock = mock(Clock.class);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final PaperService papers = mock(PaperService.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final RedisLock lock = mock(RedisLock.class);
    private final RedisLock.Lease lease = mock(RedisLock.Lease.class);
    private final PaperGenerationJobService jobs = new PaperGenerationJobService(papers, models, lock, clock, worker);

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenAnswer(call -> now.get());
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.of(lease));
        when(models.withCurrent(anyBoolean(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
    }

    @AfterEach
    void tearDown() {
        jobs.shutdown();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"TCP", " "})
    void followsPaperServiceCallbacksWithAndWithoutSelection(String description) throws Exception {
        LlmSupport llm = mock(LlmSupport.class);
        var json = new ObjectMapper();
        when(llm.completeJson(startsWith("请从以下"))).thenReturn(json.readTree("{\"points\":[\"TCP\"]}"));
        when(llm.completeJson(startsWith("请根据复习包"))).thenReturn(json.readTree("""
                {"questions":[{"pointName":"TCP","stem":"请说明 TCP 三次握手的流程。","answer":"SYN、SYN-ACK、ACK"}]}
                """));
        PaperService realPapers = paperService(llm);
        var jobId = new AtomicReference<String>();
        var steps = new ArrayList<Step>();
        when(papers.generate(eq(RUN_ID), eq(description), any(PaperService.ProgressSink.class))).thenAnswer(call -> {
            assertThat(UserContext.current()).isEqualTo(USER_ID);
            assertThat(UserContext.requiresOwnKey()).isTrue();
            PaperService.ProgressSink report = call.getArgument(2);
            return realPapers.generate(RUN_ID, description, (stage, percent) -> {
                report.update(stage, percent);
                var view = jobs.get(RUN_ID, USER_ID, jobId.get());
                assertThat(view.papers()).isNull();
                assertThat(view.status()).isEqualTo(PaperGenerationJobService.Status.RUNNING);
                steps.add(new Step(view.stage(), view.percent()));
            });
        });

        var releaseWorker = new CountDownLatch(1);
        worker.submit(() -> releaseWorker.await(5, SECONDS));
        try {
            var start = jobs.start(RUN_ID, USER_ID, true, description);
            jobId.set(start.jobId());
            var initial = jobs.get(RUN_ID, USER_ID, start.jobId());
            assertThat(initial.stage()).isEqualTo(PaperService.Stage.PREPARING);
            assertThat(initial.percent()).isEqualTo(5);
            assertThat(initial.estimatedMs()).isEqualTo(75_000);
            assertThat(initial.papers()).isNull();
        } finally {
            releaseWorker.countDown();
        }
        awaitWorker();

        var completed = jobs.get(RUN_ID, USER_ID, jobId.get());
        steps.add(new Step(completed.stage(), completed.percent()));
        assertThat(steps).containsExactly(
                new Step(PaperService.Stage.SELECTING, 20),
                new Step(PaperService.Stage.GENERATING, 25),
                new Step(PaperService.Stage.GENERATING, 85),
                new Step(PaperService.Stage.SAVING, 92),
                new Step(PaperService.Stage.DONE, 100));
        assertThat(completed.status()).isEqualTo(PaperGenerationJobService.Status.DONE);
        assertThat(completed.papers().answer().questions().get(0).answer()).isEqualTo("SYN、SYN-ACK、ACK");
        assertThat(completed.papers().blank().questions().get(0).answer()).isNull();
        verify(llm, times(description == null || description.isBlank() ? 1 : 2)).completeJson(anyString());
        var order = inOrder(lock, models, papers, lease);
        order.verify(lock).tryAcquire(RUN_ID);
        order.verify(models).withCurrent(eq(true), any());
        order.verify(papers).generate(eq(RUN_ID), eq(description), any(PaperService.ProgressSink.class));
        order.verify(lease).close();
    }

    @Test
    void estimatesFromTheLastFiveSuccessesAndKeepsEachJobsEstimateStable() throws Exception {
        assertThat(completeIn(USER_ID, 60_000).estimatedMs()).isEqualTo(75_000);
        var job = completeIn(USER_ID, 40_000);
        assertThat(job.estimatedMs()).isEqualTo(60_000);
        assertThat(completeIn(USER_ID, 80_000).estimatedMs()).isEqualTo(50_000);
        completeIn(USER_ID, 100_000);
        completeIn(USER_ID, 120_000);
        assertThat(completeIn(USER_ID, 160_000).estimatedMs()).isEqualTo(80_000);
        assertThat(completeIn(USER_ID, 100_000).estimatedMs()).isEqualTo(100_000);
        assertThat(jobs.get(RUN_ID, USER_ID, job.jobId()).estimatedMs()).isEqualTo(60_000);
    }

    @Test
    void clampsEstimatesAndUsesSeparateHistoryForEachUser() throws Exception {
        completeIn(USER_ID, 5_000);
        assertThat(completeIn(USER_ID, 5_000).estimatedMs()).isEqualTo(20_000);
        assertThat(completeIn(8L, 400_000).estimatedMs()).isEqualTo(75_000);
        assertThat(completeIn(8L, 400_000).estimatedMs()).isEqualTo(300_000);
    }

    @Test
    void completedPapersExpireTenMinutesAfterFinishing() throws Exception {
        var start = completeIn(USER_ID, 25_000);
        advance(599_999);
        var view = jobs.get(RUN_ID, USER_ID, start.jobId());
        assertThat(view.papers()).isEqualTo(PAPERS);
        assertThat(view.elapsedMs()).isEqualTo(25_000);
        assertThatThrownBy(() -> jobs.get("another-run", USER_ID, start.jobId()))
                .isInstanceOf(MaterialNotFoundException.class);
        assertThatThrownBy(() -> jobs.get(RUN_ID, 8L, start.jobId()))
                .isInstanceOf(MaterialNotFoundException.class);
        advance(1);
        assertThatThrownBy(() -> jobs.get(RUN_ID, USER_ID, start.jobId()))
                .isInstanceOf(MaterialNotFoundException.class).hasMessage("生成任务不存在");
    }

    @Test
    void busyLockFailsTheJobWithoutUsingTheModelOrCountingAsASuccess() throws Exception {
        when(lock.tryAcquire(RUN_ID)).thenReturn(Optional.empty());
        var start = jobs.start(RUN_ID, USER_ID, true, null);
        awaitWorker();

        var view = jobs.get(RUN_ID, USER_ID, start.jobId());
        assertThat(view.status()).isEqualTo(PaperGenerationJobService.Status.FAILED);
        assertThat(view.error()).isEqualTo("正在生成模拟卷，请稍候");
        assertThat(view.papers()).isNull();
        verifyNoInteractions(models, papers, lease);
        assertThat(jobs.start(RUN_ID, USER_ID, true, null).estimatedMs()).isEqualTo(75_000);
        awaitWorker();
    }

    @Test
    void releasesTheLockWhenGenerationFails() throws Exception {
        when(papers.generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class)))
                .thenThrow(new IllegalStateException("LLM 调用失败"));
        var start = jobs.start(RUN_ID, USER_ID, false, null);
        awaitWorker();

        var view = jobs.get(RUN_ID, USER_ID, start.jobId());
        assertThat(view.status()).isEqualTo(PaperGenerationJobService.Status.FAILED);
        assertThat(view.error()).isEqualTo("LLM 调用失败");
        assertThat(view.papers()).isNull();
        verify(lease).close();
    }

    @Test
    void generatingPercentInterpolatesWithElapsedTimeAndStopsAtEightyFive() throws Exception {
        var release = new CountDownLatch(1);
        when(papers.generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class))).thenAnswer(call -> {
            PaperService.ProgressSink report = call.getArgument(2);
            report.update(PaperService.Stage.GENERATING, 25);
            release.await(5, SECONDS);
            return PAPERS;
        });
        var start = jobs.start(RUN_ID, USER_ID, false, null);
        awaitStage(start.jobId(), PaperService.Stage.GENERATING);

        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(25);
        advance(37_500);
        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(55);
        advance(75_000);
        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(85);

        release.countDown();
        awaitWorker();
        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(100);
    }

    @Test
    void serviceReportedEightyFiveIsNotLoweredByInterpolation() throws Exception {
        var release = new CountDownLatch(1);
        when(papers.generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class))).thenAnswer(call -> {
            PaperService.ProgressSink report = call.getArgument(2);
            report.update(PaperService.Stage.GENERATING, 25);
            report.update(PaperService.Stage.GENERATING, 85);
            release.await(5, SECONDS);
            return PAPERS;
        });
        var start = jobs.start(RUN_ID, USER_ID, false, null);
        awaitStage(start.jobId(), PaperService.Stage.GENERATING);
        advance(10_000);

        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(85);
        advance(50_000);
        assertThat(jobs.get(RUN_ID, USER_ID, start.jobId()).percent()).isEqualTo(85);

        release.countDown();
        awaitWorker();
    }

    @Test
    void rejectsExcessJobsWithoutRetainingTheirStateWhenTheBoundedQueueIsFull() throws Exception {
        Map<String, PaperGenerationJob> rows = new ConcurrentHashMap<>();
        PaperGenerationJobMapper mapper = inMemoryMapper(rows);
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(2);
        when(papers.generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class))).thenAnswer(call -> {
            started.countDown();
            try {
                assertThat(release.await(10, SECONDS)).isTrue();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
            return PAPERS;
        });
        var bounded = new PaperGenerationJobService(papers, models, lock, mapper);
        List<String> acceptedIds = new ArrayList<>();
        try {
            acceptedIds.add(bounded.start(RUN_ID, USER_ID, false, null).jobId());
            acceptedIds.add(bounded.start(RUN_ID, USER_ID, false, null).jobId());
            assertThat(started.await(5, SECONDS)).isTrue();
            for (int index = 0; index < 16; index++) {
                acceptedIds.add(bounded.start(RUN_ID, USER_ID, false, null).jobId());
            }

            assertThatThrownBy(() -> bounded.start(RUN_ID, USER_ID, false, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("较多")
                    .hasCauseInstanceOf(RejectedExecutionException.class);

            var inserts = ArgumentCaptor.forClass(PaperGenerationJob.class);
            verify(mapper, times(19)).insert(inserts.capture());
            String rejectedId = inserts.getAllValues().get(18).getJobId();
            verify(mapper).deleteById(rejectedId);
            assertThat(rows.keySet()).containsExactlyInAnyOrderElementsOf(acceptedIds);
            assertThatThrownBy(() -> bounded.get(RUN_ID, USER_ID, rejectedId))
                    .isInstanceOf(MaterialNotFoundException.class);
            assertThat(bounded.get(RUN_ID, USER_ID, acceptedIds.get(17)).status())
                    .isEqualTo(PaperGenerationJobService.Status.RUNNING);
        } finally {
            bounded.shutdown();
            release.countDown();
        }
        assertThat(finished.await(5, SECONDS)).isTrue();
    }

    @Test
    void persistsCompletedJobAndRestoresItFromDatabaseAfterMemoryMiss() throws Exception {
        Map<String, PaperGenerationJob> rows = new ConcurrentHashMap<>();
        PaperGenerationJobMapper mapper = inMemoryMapper(rows);
        when(papers.generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class))).thenAnswer(call -> {
            PaperService.ProgressSink sink = call.getArgument(2);
            sink.update(PaperService.Stage.SELECTING, 20);
            sink.update(PaperService.Stage.GENERATING, 25);
            advance(1_000);
            return PAPERS;
        });
        var service = new PaperGenerationJobService(papers, models, lock, mapper, clock, worker);

        var start = service.start(RUN_ID, USER_ID, false, null);
        awaitWorker();

        assertThat(rows).hasSize(1);
        var stored = rows.get(start.jobId());
        assertThat(stored.getStatus()).isEqualTo("DONE");
        assertThat(stored.getStage()).isEqualTo("DONE");
        assertThat(stored.getPercent()).isEqualTo(100);
        assertThat(stored.getEstimatedMs()).isEqualTo(75_000);
        assertThat(stored.getFinishedAt()).isNotNull();
        assertThat(stored.getResultJson()).contains("ANSWER", "BLANK");
        verify(mapper, atLeast(3)).updateById(any(PaperGenerationJob.class));

        var restored = new PaperGenerationJobService(papers, models, lock, mapper, clock, worker);
        var view = restored.get(RUN_ID, USER_ID, start.jobId());

        assertThat(view.status()).isEqualTo(PaperGenerationJobService.Status.DONE);
        assertThat(view.stage()).isEqualTo(PaperService.Stage.DONE);
        assertThat(view.percent()).isEqualTo(100);
        assertThat(view.estimatedMs()).isEqualTo(75_000);
        assertThat(view.elapsedMs()).isEqualTo(1_000);
        assertThat(view.error()).isNull();
        assertThat(view.papers()).isEqualTo(PAPERS);
        assertThatThrownBy(() -> restored.get("another-run", USER_ID, start.jobId()))
                .isInstanceOf(MaterialNotFoundException.class);
        assertThatThrownBy(() -> restored.get(RUN_ID, 8L, start.jobId()))
                .isInstanceOf(MaterialNotFoundException.class);
    }

    @Test
    void restoresAnOrphanRunningJobAsFailedFromDatabase() {
        Map<String, PaperGenerationJob> rows = new ConcurrentHashMap<>();
        PaperGenerationJobMapper mapper = inMemoryMapper(rows);
        var orphan = new PaperGenerationJob();
        orphan.setJobId("orphan-1");
        orphan.setRunId(RUN_ID);
        orphan.setUserId(USER_ID);
        orphan.setStatus("RUNNING");
        orphan.setStage("GENERATING");
        orphan.setPercent(25);
        orphan.setEstimatedMs(50_000L);
        orphan.setCreatedAt(LocalDateTime.ofInstant(now.get(), ZoneId.systemDefault()));
        orphan.setUpdatedAt(LocalDateTime.ofInstant(now.get(), ZoneId.systemDefault()));
        rows.put("orphan-1", orphan);
        advance(15_000);
        var recoveredAt = LocalDateTime.ofInstant(now.get(), ZoneId.systemDefault());
        var restored = new PaperGenerationJobService(papers, models, lock, mapper, clock, worker);

        assertThatThrownBy(() -> restored.get(RUN_ID, 8L, "orphan-1")).isInstanceOf(MaterialNotFoundException.class);
        assertThat(rows.get("orphan-1").getStatus()).isEqualTo("RUNNING");
        verify(mapper, never()).updateById(any(PaperGenerationJob.class));

        var view = restored.get(RUN_ID, USER_ID, "orphan-1");

        assertThat(view.status()).isEqualTo(PaperGenerationJobService.Status.FAILED);
        assertThat(view.stage()).isEqualTo(PaperService.Stage.GENERATING);
        assertThat(view.percent()).isEqualTo(25);
        assertThat(view.error()).contains("中断");
        assertThat(view.papers()).isNull();
        assertThat(view.elapsedMs()).isEqualTo(15_000);
        assertThat(view.estimatedMs()).isEqualTo(50_000);
        assertThat(rows.get("orphan-1").getStatus()).isEqualTo("FAILED");
        assertThat(rows.get("orphan-1").getErrorMessage()).contains("中断");
        assertThat(rows.get("orphan-1").getFinishedAt()).isEqualTo(recoveredAt);
        assertThat(rows.get("orphan-1").getUpdatedAt()).isEqualTo(recoveredAt);
        advance(1_000);
        assertThat(restored.get(RUN_ID, USER_ID, "orphan-1")).isEqualTo(view);
        verify(mapper).updateById(any(PaperGenerationJob.class));
        verifyNoInteractions(papers, models, lock);
    }

    private void awaitStage(String jobId, PaperService.Stage stage) throws Exception {
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (jobs.get(RUN_ID, USER_ID, jobId).stage() == stage) return;
            Thread.sleep(10);
        }
        throw new AssertionError("未进入阶段 " + stage);
    }

    private PaperGenerationJobService.StartResult completeIn(Long userId, long elapsedMs) throws Exception {
        doAnswer(call -> {
            advance(elapsedMs);
            return PAPERS;
        }).when(papers).generate(eq(RUN_ID), isNull(), any(PaperService.ProgressSink.class));
        var start = jobs.start(RUN_ID, userId, false, null);
        awaitWorker();
        return start;
    }

    private void advance(long elapsedMs) {
        now.updateAndGet(instant -> instant.plusMillis(elapsedMs));
    }

    private void awaitWorker() throws Exception {
        worker.submit(() -> {
            assertThat(UserContext.current()).isNull();
            assertThat(UserContext.requiresOwnKey()).isFalse();
        }).get(5, SECONDS);
    }

    private static PaperService paperService(LlmSupport llm) {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), HarnessRun.class);
        PackMapper packMapper = mock(PackMapper.class);
        Pack pack = new Pack();
        pack.setId(10L);
        when(packMapper.selectOne(any())).thenReturn(pack);
        PackPointMapper pointMapper = mock(PackPointMapper.class);
        PackPoint point = new PackPoint();
        point.setId(11L);
        point.setPointName("TCP");
        when(pointMapper.selectList(any())).thenReturn(List.of(point));
        HarnessRunMapper runMapper = mock(HarnessRunMapper.class);
        when(runMapper.selectOne(any())).thenReturn(new HarnessRun());
        MockPaperMapper paperMapper = mock(MockPaperMapper.class);
        var sequence = new AtomicLong();
        when(paperMapper.insert(any(MockPaper.class))).thenAnswer(call -> {
            call.<MockPaper>getArgument(0).setId(sequence.incrementAndGet());
            return 1;
        });
        return new PaperService(packMapper, pointMapper, mock(PackEvidenceMapper.class), runMapper,
                mock(QuestionMapper.class), paperMapper, mock(MockQuestionMapper.class), llm);
    }

    private static PaperGenerationJobMapper inMemoryMapper(Map<String, PaperGenerationJob> rows) {
        PaperGenerationJobMapper mapper = mock(PaperGenerationJobMapper.class);
        when(mapper.insert(any(PaperGenerationJob.class))).thenAnswer(call -> {
            PaperGenerationJob row = call.getArgument(0);
            rows.put(row.getJobId(), copyJob(row));
            return 1;
        });
        when(mapper.updateById(any(PaperGenerationJob.class))).thenAnswer(call -> {
            PaperGenerationJob changes = call.getArgument(0);
            PaperGenerationJob stored = rows.get(changes.getJobId());
            if (stored == null) {
                return 0;
            }
            mergeJob(stored, changes);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(call -> {
            PaperGenerationJob stored = rows.get(call.getArgument(0));
            return stored == null ? null : copyJob(stored);
        });
        when(mapper.deleteById(anyString())).thenAnswer(call -> rows.remove(call.getArgument(0)) == null ? 0 : 1);
        return mapper;
    }

    private static PaperGenerationJob copyJob(PaperGenerationJob row) {
        var copy = new PaperGenerationJob();
        copy.setJobId(row.getJobId());
        copy.setRunId(row.getRunId());
        copy.setUserId(row.getUserId());
        copy.setStatus(row.getStatus());
        copy.setStage(row.getStage());
        copy.setPercent(row.getPercent());
        copy.setEstimatedMs(row.getEstimatedMs());
        copy.setErrorMessage(row.getErrorMessage());
        copy.setResultJson(row.getResultJson());
        copy.setCreatedAt(row.getCreatedAt());
        copy.setFinishedAt(row.getFinishedAt());
        copy.setUpdatedAt(row.getUpdatedAt());
        return copy;
    }

    private static void mergeJob(PaperGenerationJob target, PaperGenerationJob changes) {
        if (changes.getRunId() != null) {
            target.setRunId(changes.getRunId());
        }
        if (changes.getUserId() != null) {
            target.setUserId(changes.getUserId());
        }
        if (changes.getStatus() != null) {
            target.setStatus(changes.getStatus());
        }
        if (changes.getStage() != null) {
            target.setStage(changes.getStage());
        }
        if (changes.getPercent() != null) {
            target.setPercent(changes.getPercent());
        }
        if (changes.getEstimatedMs() != null) {
            target.setEstimatedMs(changes.getEstimatedMs());
        }
        if (changes.getErrorMessage() != null) {
            target.setErrorMessage(changes.getErrorMessage());
        }
        if (changes.getResultJson() != null) {
            target.setResultJson(changes.getResultJson());
        }
        if (changes.getCreatedAt() != null) {
            target.setCreatedAt(changes.getCreatedAt());
        }
        if (changes.getFinishedAt() != null) {
            target.setFinishedAt(changes.getFinishedAt());
        }
        if (changes.getUpdatedAt() != null) {
            target.setUpdatedAt(changes.getUpdatedAt());
        }
    }

    private record Step(PaperService.Stage stage, int percent) {}
}
