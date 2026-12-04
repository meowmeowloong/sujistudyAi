package com.sujistudy.service;

import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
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
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;

    private PackService packService;

    @BeforeEach
    void setUp() {
        var cache = new PackCache(redis, Jackson2ObjectMapperBuilder.json().build());
        packService = new PackService(packMapper, packPointMapper, packEvidenceMapper, evidenceValidator,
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
        }).when(values).set(eq(CACHE_KEY), anyString(), eq(Duration.ofMinutes(15)));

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
        doThrow(failure).when(values).set(eq(CACHE_KEY), anyString(), eq(Duration.ofMinutes(15)));

        var view = packService.getPack(RUN_ID);

        assertThat(view.pack().getRunId()).isEqualTo(RUN_ID);
        assertThat(view.points()).hasSize(1);
        verify(values).set(eq(CACHE_KEY), anyString(), eq(Duration.ofMinutes(15)));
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
