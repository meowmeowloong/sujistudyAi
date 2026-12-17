package com.sujistudy.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.UserStudyPreference;
import com.sujistudy.mapper.UserStudyPreferenceMapper;
import com.sujistudy.service.StudyPreferenceService.StudyPreferenceView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StudyPreferenceServiceTest {
    private static final Long USER_ID = 7L;
    private static final Long OTHER_USER_ID = 8L;

    private final UserStudyPreferenceMapper preferences = mock(UserStudyPreferenceMapper.class);
    private final StudyPreferenceService service = new StudyPreferenceService(preferences);

    @BeforeAll
    static void initializeMapping() {
        var mapper = new MapperBuilderAssistant(new MybatisConfiguration(), "preference-test");
        TableInfoHelper.initTableInfo(mapper, UserStudyPreference.class);
    }

    @Test
    void listsOnlyCurrentUsersPreferencesOrderedById() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 1, 10, 0);
        when(preferences.selectList(any())).thenReturn(List.of(
                preference(5L, USER_ID, "explain_style", "先给结论再推导", true, created, created.plusMinutes(2))));

        var result = service.list(USER_ID);

        assertThat(result).containsExactly(new StudyPreferenceView(5L, "explain_style", "先给结论再推导", true,
                "2026-12-01T10:02:00"));
        var query = capturedQuery();
        assertThat(query.getSqlSegment().toUpperCase()).contains("USER_ID =", "ORDER BY ID ASC");
        assertThat(query.getParamNameValuePairs().values()).contains(USER_ID);
    }

    @Test
    void readsOnlyConfirmedPreferencesForTheCurrentUser() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 1, 10, 0);
        when(preferences.selectList(any())).thenReturn(List.of(
                preference(5L, USER_ID, "explain_style", "先给结论再推导", true, created, created)));

        var result = service.confirmed(USER_ID);

        assertThat(result).extracting(StudyPreferenceView::prefValue).containsExactly("先给结论再推导");
        var query = capturedQuery();
        assertThat(query.getSqlSegment().toUpperCase()).contains("USER_ID =", "CONFIRMED =");
        assertThat(query.getParamNameValuePairs().values()).contains(USER_ID, true);
    }

    @Test
    void confirmedReturnsEmptyWithoutQueryingWhenUserIdIsMissing() {
        assertThat(service.confirmed(null)).isEmpty();
        verifyNoInteractions(preferences);
    }

    @Test
    void insertsAndConfirmsANewPreference() {
        when(preferences.selectOne(any())).thenReturn(null);
        when(preferences.insert(any(UserStudyPreference.class))).thenAnswer(call -> {
            call.<UserStudyPreference>getArgument(0).setId(9L);
            return 1;
        });

        var view = service.confirm(USER_ID, "explain_style", "  先给结论再推导  ", null);

        assertThat(view.id()).isEqualTo(9L);
        assertThat(view.prefKey()).isEqualTo("explain_style");
        assertThat(view.prefValue()).isEqualTo("先给结论再推导");
        assertThat(view.confirmed()).isTrue();
        assertThat(view.updatedAt()).isNotBlank();
        var inserted = ArgumentCaptor.forClass(UserStudyPreference.class);
        verify(preferences).insert(inserted.capture());
        assertThat(inserted.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(inserted.getValue().getPrefKey()).isEqualTo("explain_style");
        assertThat(inserted.getValue().getPrefValue()).isEqualTo("先给结论再推导");
        assertThat(inserted.getValue().getConfirmed()).isTrue();
        assertThat(inserted.getValue().getCreatedAt()).isNotNull()
                .isEqualTo(inserted.getValue().getUpdatedAt());
        var selectQuery = capturedSelectOneQuery();
        assertThat(selectQuery.getSqlSegment().toUpperCase()).contains("USER_ID =", "PREF_KEY =");
        assertThat(selectQuery.getParamNameValuePairs().values()).contains(USER_ID, "explain_style");
    }

    @Test
    void updatesAnExistingPreferenceWithoutChangingCreationTime() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 1, 10, 0);
        var existing = preference(5L, USER_ID, "explain_style", "旧值", true, created, created);
        when(preferences.selectOne(any())).thenReturn(existing);

        var view = service.confirm(USER_ID, "explain_style", "详细推导", false);

        assertThat(view).extracting(StudyPreferenceView::id, StudyPreferenceView::prefValue,
                StudyPreferenceView::confirmed).containsExactly(5L, "详细推导", false);
        assertThat(existing.getCreatedAt()).isEqualTo(created);
        assertThat(existing.getUpdatedAt()).isAfter(created);
        verify(preferences).updateById(existing);
        verify(preferences, never()).insert(any(UserStudyPreference.class));
    }

    @Test
    void updatesTheExistingRowWhenAConcurrentInsertHitsTheUniqueKey() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 1, 10, 0);
        var existing = preference(5L, USER_ID, "explain_style", "原值", true, created, created);
        when(preferences.selectOne(any())).thenReturn(null, existing);
        when(preferences.insert(any(UserStudyPreference.class)))
                .thenThrow(new DuplicateKeyException("duplicate preference"));

        var view = service.confirm(USER_ID, "explain_style", "新值", true);

        assertThat(view.id()).isEqualTo(5L);
        assertThat(view.prefValue()).isEqualTo("新值");
        verify(preferences).updateById(existing);
    }

    @Test
    void deletesOnlyTheCurrentUsersMatchingPreference() {
        service.delete(OTHER_USER_ID, "explain_style");

        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(preferences).delete(captor.capture());
        @SuppressWarnings("unchecked")
        var query = (LambdaQueryWrapper<UserStudyPreference>) captor.getValue();
        query.getSqlSegment();
        assertThat(query.getParamNameValuePairs().values()).contains(OTHER_USER_ID, "explain_style")
                .doesNotContain(USER_ID);
        assertThat(query.getSqlSegment().toUpperCase()).contains("USER_ID =", "PREF_KEY =");
    }

    @Test
    void rejectsInvalidKeysValuesAndMissingUserBeforeTouchingTheDatabase() {
        assertThatThrownBy(() -> service.list(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.confirm(null, "explain_style", "值", true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.delete(USER_ID, " "))
                .isInstanceOf(IllegalArgumentException.class);

        for (String key : List.of("", " ", "a/b", "a b", "讲解风格", "a".repeat(65))) {
            assertThatThrownBy(() -> service.confirm(USER_ID, key, "值", true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String value : new String[]{null, "", "   ", "字".repeat(1001)}) {
            assertThatThrownBy(() -> service.confirm(USER_ID, "explain_style", value, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(preferences);
    }

    private LambdaQueryWrapper<UserStudyPreference> capturedQuery() {
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(preferences).selectList(captor.capture());
        @SuppressWarnings("unchecked")
        var query = (LambdaQueryWrapper<UserStudyPreference>) captor.getValue();
        query.getSqlSegment();
        return query;
    }

    private LambdaQueryWrapper<UserStudyPreference> capturedSelectOneQuery() {
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(preferences).selectOne(captor.capture());
        @SuppressWarnings("unchecked")
        var query = (LambdaQueryWrapper<UserStudyPreference>) captor.getValue();
        query.getSqlSegment();
        return query;
    }

    private static UserStudyPreference preference(long id, Long userId, String key, String value, boolean confirmed,
                                                   LocalDateTime createdAt, LocalDateTime updatedAt) {
        var row = new UserStudyPreference();
        row.setId(id);
        row.setUserId(userId);
        row.setPrefKey(key);
        row.setPrefValue(value);
        row.setConfirmed(confirmed);
        row.setCreatedAt(createdAt);
        row.setUpdatedAt(updatedAt);
        return row;
    }
}
