package com.sujistudy.service;

import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEmphasis;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoEmphasisItem;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEmphasisMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.mapper.VideoEmphasisItemMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PackServiceTest {

    private static final String RUN_ID = "run-test";
    private static final String CACHE_KEY = "sujistudy:pack:run-test";

    @Mock private PackMapper packMapper;
    @Mock private PackPointMapper packPointMapper;
    @Mock private PackEvidenceMapper packEvidenceMapper;
    @Mock private EvidenceValidator evidenceValidator;
    @Mock private PackQuickRefMapper packQuickRefMapper;
    @Mock private PackContrastMapper packContrastMapper;
    @Mock private PackContrastEvidenceMapper packContrastEvidenceMapper;
    @Mock private PointSupplementMapper pointSupplementMapper;
    @Mock private PackEmphasisMapper packEmphasisMapper;
    @Mock private VideoEmphasisMapper videoEmphasisMapper;
    @Mock private VideoEmphasisItemMapper videoEmphasisItemMapper;
    @Mock private ExamFrequencyService examFrequencyService;
    @Mock private PackPointQuestionMapper packPointQuestionMapper;
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;

    private PackService packService;
    private PackCache cache;

    @BeforeEach
    void setUp() {
        cache = new PackCache(redis, Jackson2ObjectMapperBuilder.json().build());
        packService = newPackService(false);
    }

    private PackService newPackService(boolean withEmphasis) {
        if (withEmphasis) {
            return new PackService(packMapper, packPointMapper, packEvidenceMapper, evidenceValidator,
                    packQuickRefMapper, packContrastMapper, packContrastEvidenceMapper, pointSupplementMapper,
                    cache, packEmphasisMapper, videoEmphasisMapper, videoEmphasisItemMapper);
        }
        return new PackService(packMapper, packPointMapper, packEvidenceMapper, evidenceValidator,
                packQuickRefMapper, packContrastMapper, packContrastEvidenceMapper, pointSupplementMapper, cache);
    }

    private void givenPersistence() {
        doAnswer(invocation -> {
            Pack pack = invocation.getArgument(0);
            pack.setId(100L);
            return 1;
        }).when(packMapper).insert(any(Pack.class));
        doAnswer(invocation -> {
            PackPoint point = invocation.getArgument(0);
            point.setId(200L);
            return 1;
        }).when(packPointMapper).insert(any(PackPoint.class));
        when(packEvidenceMapper.insert(any(PackEvidence.class))).thenReturn(1);
    }

    @Test
    void persistMarksPointPendingWhenEvidenceInvalid() {
        givenPersistence();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(false, "页码越界：120/80"));

        packService.persist(RUN_ID, context());

        assertEquals("PENDING_CONFIRM", insertedPoint().getStatus());
        PackEvidence evidence = insertedEvidence();
        assertEquals("PENDING_CONFIRM", evidence.getStatus());
        assertEquals("页码越界：120/80", evidence.getReason());
        verify(redis).delete(CACHE_KEY);
    }

    @Test
    void persistKeepsPointDoneWhenEvidenceValid() {
        givenPersistence();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(true, null));

        packService.persist(RUN_ID, context());

        assertEquals("DONE", insertedPoint().getStatus());
        PackEvidence evidence = insertedEvidence();
        assertEquals("DONE", evidence.getStatus());
        assertNull(evidence.getReason());
    }

    @Test
    void getPackReusesCachedViewWithoutRepeatingDatabaseReads() {
        givenSavedPack();
        when(redis.opsForValue()).thenReturn(values);
        AtomicReference<String> cached = new AtomicReference<>();
        when(values.get(CACHE_KEY)).thenAnswer(call -> cached.get());
        doAnswer(call -> {
            cached.set(call.getArgument(1));
            return null;
        }).when(values).set(eq(CACHE_KEY), anyString(), any(Duration.class));

        var first = packService.getPack(RUN_ID);
        var second = packService.getPack(RUN_ID);

        assertThat(second).usingRecursiveComparison().isEqualTo(first);
        assertThat(second.points().get(0).evidences().get(0).getSnippet()).isEqualTo("材料片段");
        verify(packMapper).selectOne(any());
        verify(packPointMapper).selectList(any());
        verify(packEvidenceMapper).selectList(any());
        verify(packQuickRefMapper).selectList(any());
        verify(packContrastMapper).selectList(any());
        verify(pointSupplementMapper).selectList(any());
    }

    @Test
    void getPackReturnsDatabaseViewWhenCacheReadAndWriteFail() {
        givenSavedPack();
        when(redis.opsForValue()).thenReturn(values);
        var failure = new RedisConnectionFailureException("fixture connection error");
        when(values.get(CACHE_KEY)).thenThrow(failure);
        doThrow(failure).when(values).set(eq(CACHE_KEY), anyString(), any(Duration.class));

        var view = packService.getPack(RUN_ID);

        assertThat(view.pack().getRunId()).isEqualTo(RUN_ID);
        assertThat(view.points()).hasSize(1);
        verify(values).set(eq(CACHE_KEY), anyString(), any(Duration.class));
    }

    @Test
    void persistBindsEmphasisToBestPointByBigramOverlapAndLeavesUnmatchedNull() {
        givenPersistenceWithIncrementingPointIds();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        VideoEmphasis emphasis = new VideoEmphasis();
        emphasis.setId(301L);
        emphasis.setMaterialId(11L);
        emphasis.setStatus("READY");
        when(videoEmphasisMapper.selectList(any())).thenReturn(List.of(emphasis));
        VideoEmphasisItem matched = new VideoEmphasisItem();
        matched.setEmphasisId(301L);
        matched.setSeq(1);
        matched.setCategory("MUST_TEST");
        matched.setSummary("牛顿第二定律必考");
        matched.setQuoteText("牛顿第二定律是核心考点");
        matched.setStartMs(1000L);
        matched.setEndMs(3000L);
        VideoEmphasisItem unmatched = new VideoEmphasisItem();
        unmatched.setEmphasisId(301L);
        unmatched.setSeq(2);
        unmatched.setCategory("TRAP");
        unmatched.setSummary("今天天气不错");
        unmatched.setQuoteText("大家安静听讲");
        unmatched.setStartMs(4000L);
        unmatched.setEndMs(5000L);
        when(videoEmphasisItemMapper.selectList(any())).thenReturn(List.of(matched, unmatched));

        newPackService(true).persist(RUN_ID, emphasisContext());

        ArgumentCaptor<PackEmphasis> captor = ArgumentCaptor.forClass(PackEmphasis.class);
        verify(packEmphasisMapper, times(2)).insert(captor.capture());
        List<PackEmphasis> rows = captor.getAllValues();
        assertThat(rows.get(0).getPackId()).isEqualTo(100L);
        assertThat(rows.get(0).getMaterialId()).isEqualTo(11L);
        assertThat(rows.get(0).getPointId()).isEqualTo(200L);
        assertThat(rows.get(0).getCategory()).isEqualTo("MUST_TEST");
        assertThat(rows.get(0).getSummary()).isEqualTo("牛顿第二定律必考");
        assertThat(rows.get(0).getStartMs()).isEqualTo(1000L);
        assertThat(rows.get(0).getEndMs()).isEqualTo(3000L);
        assertThat(rows.get(0).getOrderIndex()).isZero();
        assertThat(rows.get(1).getPointId()).isNull();
        assertThat(rows.get(1).getOrderIndex()).isEqualTo(1);
        verify(videoEmphasisMapper).selectList(any());
        verify(videoEmphasisItemMapper).selectList(any());
    }

    @Test
    void getPackReturnsPersistedEmphasisRowsInOrder() {
        givenSavedPack();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(CACHE_KEY)).thenReturn(null);
        PackEmphasis row = new PackEmphasis();
        row.setId(401L);
        row.setPackId(100L);
        row.setMaterialId(11L);
        row.setCategory("SCOPE");
        row.setSummary("期末范围");
        row.setStartMs(1000L);
        row.setEndMs(2000L);
        row.setOrderIndex(0);
        when(packEmphasisMapper.selectList(any())).thenReturn(List.of(row));

        var view = newPackService(true).getPack(RUN_ID);

        assertThat(view.emphases()).containsExactly(row);
        verify(packEmphasisMapper).selectList(any());
    }

    @Test
    void legacyFiveArgumentPackViewDefaultsEmphasesToEmptyList() {
        Pack pack = new Pack();
        var view = new PackService.PackView(pack, List.of(), List.of(), List.of(), List.of());

        assertThat(view.emphases()).isEmpty();
        assertThat(view.pointQuestions()).isEmpty();

        var sixArgument = new PackService.PackView(pack, List.of(), List.of(), List.of(), List.of(),
                List.of());
        assertThat(sixArgument.emphases()).isEmpty();
        assertThat(sixArgument.pointQuestions()).isEmpty();
    }

    @Test
    void persistTriggersExamFrequencyRecalculationAfterSavingPoints() {
        givenPersistence();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        PackService service = newPackService(false);
        service.setExamFrequencyService(examFrequencyService);

        service.persist(RUN_ID, context());

        verify(examFrequencyService).recalculate(100L, List.of());
        verify(redis).delete(CACHE_KEY);
    }

    @Test
    void persistKeepsNotesWhenExamFrequencyRecalculationFails() {
        givenPersistence();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        doThrow(new IllegalStateException("考频模型异常"))
                .when(examFrequencyService).recalculate(100L, List.of());
        PackService service = newPackService(false);
        service.setExamFrequencyService(examFrequencyService);

        assertDoesNotThrow(() -> service.persist(RUN_ID, context()));

        assertEquals("DONE", insertedPoint().getStatus());
        verify(packPointMapper).insert(any(PackPoint.class));
        verify(redis).delete(CACHE_KEY);
    }

    @Test
    void persistClearsPreviousPackPointQuestionsWhenReplacingExistingPack() {
        Pack oldPack = new Pack();
        oldPack.setId(90L);
        oldPack.setRunId(RUN_ID);
        PackPoint oldPoint = new PackPoint();
        oldPoint.setId(91L);
        oldPoint.setPackId(90L);
        when(packMapper.selectOne(any())).thenReturn(oldPack);
        when(packPointMapper.selectList(any())).thenReturn(List.of(oldPoint));
        givenPersistence();
        when(evidenceValidator.validate(any(), any()))
                .thenReturn(new EvidenceValidator.Validation(true, null));
        PackService service = newPackService(false);
        service.setPackPointQuestionMapper(packPointQuestionMapper);

        service.persist(RUN_ID, context());

        verify(packEvidenceMapper).delete(any());
        verify(packPointMapper).delete(any());
        verify(packPointQuestionMapper).delete(any());
    }

    @Test
    void getPackIncludesPersistedPointQuestionMappingsAndToleratesLegacyCache() {
        givenSavedPack();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(CACHE_KEY)).thenReturn(null);
        PackPointQuestion mapping = new PackPointQuestion();
        mapping.setId(501L);
        mapping.setPackId(100L);
        mapping.setPointId(200L);
        mapping.setMaterialId(11L);
        mapping.setQuestionId(301L);
        mapping.setSourceType("PAST_EXAM");
        mapping.setYearTag("2023期末");
        mapping.setIsRepeatStem(true);
        mapping.setMatchReason("命中");
        when(packPointQuestionMapper.selectList(any())).thenReturn(List.of(mapping));
        PackService service = newPackService(false);
        service.setPackPointQuestionMapper(packPointQuestionMapper);

        var view = service.getPack(RUN_ID);

        assertThat(view.pointQuestions()).containsExactly(mapping);
        verify(packPointQuestionMapper).selectList(any());
    }

    private void givenPersistenceWithIncrementingPointIds() {
        doAnswer(invocation -> {
            Pack pack = invocation.getArgument(0);
            pack.setId(100L);
            return 1;
        }).when(packMapper).insert(any(Pack.class));
        AtomicLong nextPointId = new AtomicLong(200L);
        doAnswer(invocation -> {
            PackPoint point = invocation.getArgument(0);
            point.setId(nextPointId.getAndIncrement());
            return 1;
        }).when(packPointMapper).insert(any(PackPoint.class));
        when(packEvidenceMapper.insert(any(PackEvidence.class))).thenReturn(1);
    }

    private void givenSavedPack() {
        Pack pack = new Pack();
        pack.setId(100L);
        pack.setRunId(RUN_ID);
        PackPoint point = new PackPoint();
        point.setId(200L);
        point.setPackId(pack.getId());
        PackEvidence evidence = new PackEvidence();
        evidence.setPointId(point.getId());
        evidence.setSnippet("材料片段");
        when(packMapper.selectOne(any())).thenReturn(pack);
        when(packPointMapper.selectList(any())).thenReturn(List.of(point));
        when(packEvidenceMapper.selectList(any())).thenReturn(List.of(evidence));
    }

    private HarnessContext context() {
        HarnessContext ctx = new HarnessContext(RUN_ID, List.of(), false);
        ctx.putState("outline", List.of(Map.of("section", "第一章", "point", "考点A")));
        NoteClaim claim = new NoteClaim("第一章", "考点A", "结论A", List.of(Map.of(
                "evType", "LECTURE_PAGE",
                "materialId", "1",
                "locatorJson", "{\"materialId\":1,\"page\":120}",
                "snippet", "片段")));
        ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(claim), "DONE")));
        return ctx;
    }

    private HarnessContext emphasisContext() {
        HarnessContext ctx = new HarnessContext(RUN_ID, List.of(11L), false);
        ctx.putState("outline", List.of(
                Map.of("section", "第一章", "point", "牛顿第二定律"),
                Map.of("section", "第二章", "point", "动量守恒")));
        NoteClaim first = new NoteClaim("第一章", "牛顿第二定律", "结论一", List.of(Map.of(
                "evType", "LECTURE_PAGE",
                "materialId", "1",
                "locatorJson", "{\"materialId\":1,\"page\":1}",
                "snippet", "片段一")));
        NoteClaim second = new NoteClaim("第二章", "动量守恒", "结论二", List.of(Map.of(
                "evType", "LECTURE_PAGE",
                "materialId", "1",
                "locatorJson", "{\"materialId\":1,\"page\":2}",
                "snippet", "片段二")));
        ctx.putState("batches", List.of(new ClaimBatch("b1", List.of(first, second), "DONE")));
        return ctx;
    }

    private PackPoint insertedPoint() {
        ArgumentCaptor<PackPoint> captor = ArgumentCaptor.forClass(PackPoint.class);
        verify(packPointMapper).insert(captor.capture());
        return captor.getValue();
    }

    private PackEvidence insertedEvidence() {
        ArgumentCaptor<PackEvidence> captor = ArgumentCaptor.forClass(PackEvidence.class);
        verify(packEvidenceMapper).insert(captor.capture());
        return captor.getValue();
    }
}
