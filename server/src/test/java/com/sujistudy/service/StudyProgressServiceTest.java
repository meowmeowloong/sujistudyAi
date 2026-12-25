package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackEmphasis;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointProgressMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.StudyProgressService.PointMasteryResult;
import com.sujistudy.service.StudyProgressService.StudyProgressView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StudyProgressServiceTest {

    @Mock
    private PackPointProgressMapper progressMapper;
    @Mock
    private PackMapper packMapper;
    @Mock
    private PackPointMapper packPointMapper;
    @InjectMocks
    private StudyProgressService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(
                new MybatisConfiguration(), "study-progress-test");
        for (Class<?> entity : List.of(Pack.class, PackPoint.class, PackEvidence.class, PackQuickRef.class,
                PackContrast.class, PointSupplement.class, PackEmphasis.class, PackPointQuestion.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @Test
    void generatesSqliteUpsertSql() {
        assertUpsertSql("sqlite", """
                INSERT INTO pack_point_progress (user_id, run_id, point_id, mastered)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(user_id, point_id) DO UPDATE SET
                    run_id = excluded.run_id,
                    mastered = excluded.mastered,
                    updated_at = CURRENT_TIMESTAMP
                """);
    }

    @Test
    void generatesMysqlUpsertSql() {
        assertUpsertSql("mysql", """
                INSERT INTO pack_point_progress (user_id, run_id, point_id, mastered)
                VALUES (?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    run_id = VALUES(run_id),
                    mastered = VALUES(mastered),
                    updated_at = CURRENT_TIMESTAMP
                """);
    }

    @Test
    void returnsMasteredPointIdsForRun() {
        when(progressMapper.listMasteredPointIds(7L, "run-1")).thenReturn(List.of(200L, 201L));

        StudyProgressView view = service.getProgress("run-1", 7L);

        assertThat(view.runId()).isEqualTo("run-1");
        assertThat(view.masteredPointIds()).containsExactly(200L, 201L);
        verify(progressMapper).listMasteredPointIds(7L, "run-1");
    }

    @Test
    void returnsEmptyProgressWhenMapperReturnsNull() {
        when(progressMapper.listMasteredPointIds(7L, "run-1")).thenReturn(null);

        assertThat(service.getProgress("run-1", 7L).masteredPointIds()).isEmpty();
    }

    @Test
    void rejectsMasteryWhenPackIsMissing() {
        when(packMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service.setPointMastery("run-1", 200L, 7L, true))
                .isInstanceOf(MaterialNotFoundException.class)
                .hasMessage("复习笔记不存在");
        verifyNoInteractions(progressMapper, packPointMapper);
    }

    @Test
    void rejectsMasteryWhenPointBelongsToAnotherPack() {
        when(packMapper.selectOne(any())).thenReturn(pack(100L, "run-1"));
        when(packPointMapper.selectById(200L)).thenReturn(point(200L, 999L));

        assertThatThrownBy(() -> service.setPointMastery("run-1", 200L, 7L, true))
                .isInstanceOf(MaterialNotFoundException.class)
                .hasMessage("考点不存在");
        verifyNoInteractions(progressMapper);
    }

    @Test
    void rejectsMasteryWhenPointIsMissing() {
        when(packMapper.selectOne(any())).thenReturn(pack(100L, "run-1"));
        when(packPointMapper.selectById(200L)).thenReturn(null);

        assertThatThrownBy(() -> service.setPointMastery("run-1", 200L, 7L, false))
                .isInstanceOf(MaterialNotFoundException.class)
                .hasMessage("考点不存在");
        verifyNoInteractions(progressMapper);
    }

    @Test
    void upsertsMasteredPointAndReturnsUpdatedProgress() {
        when(packMapper.selectOne(any())).thenReturn(pack(100L, "run-1"));
        when(packPointMapper.selectById(200L)).thenReturn(point(200L, 100L));
        when(progressMapper.upsert(7L, "run-1", 200L, 1)).thenReturn(1);
        when(progressMapper.listMasteredPointIds(7L, "run-1")).thenReturn(List.of(200L, 201L));

        PointMasteryResult result = service.setPointMastery("run-1", 200L, 7L, true);

        assertThat(result.runId()).isEqualTo("run-1");
        assertThat(result.pointId()).isEqualTo(200L);
        assertThat(result.mastered()).isTrue();
        assertThat(result.masteredPointIds()).containsExactly(200L, 201L);
        verify(progressMapper).upsert(7L, "run-1", 200L, 1);
        verify(progressMapper).listMasteredPointIds(7L, "run-1");
    }

    @Test
    void upsertsUnmasteredPointAsZero() {
        when(packMapper.selectOne(any())).thenReturn(pack(100L, "run-1"));
        when(packPointMapper.selectById(200L)).thenReturn(point(200L, 100L));
        when(progressMapper.upsert(7L, "run-1", 200L, 0)).thenReturn(1);
        when(progressMapper.listMasteredPointIds(7L, "run-1")).thenReturn(List.of());

        PointMasteryResult result = service.setPointMastery("run-1", 200L, 7L, false);

        assertThat(result.mastered()).isFalse();
        assertThat(result.masteredPointIds()).isEmpty();
        verify(progressMapper).upsert(7L, "run-1", 200L, 0);
    }

    @Test
    void packViewForUserCarriesMasteredPointIdsWithoutPollutingPlainView() {
        PackMapper packs = mock(PackMapper.class);
        PackPointMapper points = mock(PackPointMapper.class);
        PackEvidenceMapper evidences = mock(PackEvidenceMapper.class);
        EvidenceValidator validator = mock(EvidenceValidator.class);
        PackQuickRefMapper quickRefs = mock(PackQuickRefMapper.class);
        PackContrastMapper contrasts = mock(PackContrastMapper.class);
        PackContrastEvidenceMapper contrastEvidence = mock(PackContrastEvidenceMapper.class);
        PointSupplementMapper supplements = mock(PointSupplementMapper.class);
        PackCache cache = mock(PackCache.class);
        StudyProgressService progressService = mock(StudyProgressService.class);
        when(packs.selectOne(any())).thenReturn(pack(100L, "run-1"));
        when(progressService.getProgress("run-1", 7L))
                .thenReturn(new StudyProgressView("run-1", List.of(200L, 201L)));
        PackService packService = new PackService(packs, points, evidences, validator, quickRefs, contrasts,
                contrastEvidence, supplements, cache);
        packService.setStudyProgressService(progressService);

        PackService.PackView plain = packService.getPack("run-1");
        PackService.PackView scoped = packService.getPack("run-1", 7L);
        PackService.PackView withoutUser = packService.getPack("run-1", null);

        assertThat(plain.masteredPointIds()).isEmpty();
        assertThat(scoped.masteredPointIds()).containsExactly(200L, 201L);
        assertThat(withoutUser.masteredPointIds()).isEmpty();
        verify(progressService).getProgress("run-1", 7L);
    }

    private static void assertUpsertSql(String databaseId, String expected) {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setDatabaseId(databaseId);
        configuration.addMapper(PackPointProgressMapper.class);
        var boundSql = configuration.getMappedStatement(PackPointProgressMapper.class.getName() + ".upsert")
                .getBoundSql(Map.of("userId", 7L, "runId", "run-1", "pointId", 200L, "mastered", 1));
        assertThat(normalizeSql(boundSql.getSql())).isEqualTo(normalizeSql(expected));
    }

    private static String normalizeSql(String sql) {
        return sql.replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ").trim();
    }

    private static Pack pack(Long id, String runId) {
        Pack pack = new Pack();
        pack.setId(id);
        pack.setRunId(runId);
        return pack;
    }

    private static PackPoint point(Long id, Long packId) {
        PackPoint point = new PackPoint();
        point.setId(id);
        point.setPackId(packId);
        return point;
    }
}
