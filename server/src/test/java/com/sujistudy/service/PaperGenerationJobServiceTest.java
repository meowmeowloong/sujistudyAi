package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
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

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;import java.util.concurrent.atomic.AtomicLong;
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

    private record Step(PaperService.Stage stage, int percent) {}
}
