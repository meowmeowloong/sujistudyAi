package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.UserStudyPreference;
import com.sujistudy.mapper.UserStudyPreferenceMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Pattern;

@Service
public class StudyPreferenceService {

    public static final int MAX_KEY_LENGTH = 64;
    public static final int MAX_VALUE_LENGTH = 1000;
    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{1," + MAX_KEY_LENGTH + "}");

    private final UserStudyPreferenceMapper preferences;

    public StudyPreferenceService(UserStudyPreferenceMapper preferences) {
        this.preferences = preferences;
    }

    public List<StudyPreferenceView> list(Long userId) {
        requireUser(userId);
        return preferences.selectList(Wrappers.<UserStudyPreference>lambdaQuery()
                        .eq(UserStudyPreference::getUserId, userId)
                        .orderByAsc(UserStudyPreference::getId))
                .stream()
                .map(StudyPreferenceService::view)
                .toList();
    }

    public List<StudyPreferenceView> confirmed(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return preferences.selectList(Wrappers.<UserStudyPreference>lambdaQuery()
                        .eq(UserStudyPreference::getUserId, userId)
                        .eq(UserStudyPreference::getConfirmed, true)
                        .orderByAsc(UserStudyPreference::getId))
                .stream()
                .map(StudyPreferenceService::view)
                .toList();
    }

    public StudyPreferenceView confirm(Long userId, String prefKey, String prefValue, Boolean confirmed) {
        requireUser(userId);
        String key = requireValidKey(prefKey);
        String value = requireValidValue(prefValue);
        boolean confirmedValue = confirmed == null || confirmed;
        LocalDateTime now = LocalDateTime.now();
        UserStudyPreference existing = find(userId, key);
        if (existing != null) {
            return update(existing, value, confirmedValue, now);
        }
        var row = new UserStudyPreference();
        row.setUserId(userId);
        row.setPrefKey(key);
        row.setPrefValue(value);
        row.setConfirmed(confirmedValue);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        try {
            preferences.insert(row);
            return view(row);
        } catch (DuplicateKeyException exception) {
            UserStudyPreference raced = find(userId, key);
            if (raced == null) {
                throw exception;
            }
            return update(raced, value, confirmedValue, now);
        }
    }

    public void delete(Long userId, String prefKey) {
        requireUser(userId);
        String key = requireValidKey(prefKey);
        preferences.delete(Wrappers.<UserStudyPreference>lambdaQuery()
                .eq(UserStudyPreference::getUserId, userId)
                .eq(UserStudyPreference::getPrefKey, key));
    }

    private UserStudyPreference find(Long userId, String prefKey) {
        return preferences.selectOne(Wrappers.<UserStudyPreference>lambdaQuery()
                .eq(UserStudyPreference::getUserId, userId)
                .eq(UserStudyPreference::getPrefKey, prefKey));
    }

    private StudyPreferenceView update(UserStudyPreference existing, String value, boolean confirmed, LocalDateTime now) {
        existing.setPrefValue(value);
        existing.setConfirmed(confirmed);
        existing.setUpdatedAt(now);
        preferences.updateById(existing);
        return view(existing);
    }

    private static void requireUser(Long userId) {
        if (userId == null) {
            throw new IllegalStateException("缺少当前用户");
        }
    }

    public static String requireValidKey(String prefKey) {
        if (prefKey == null || !KEY_PATTERN.matcher(prefKey).matches()) {
            throw new IllegalArgumentException("请提供有效的偏好标识。");
        }
        return prefKey;
    }

    public static String requireValidValue(String prefValue) {
        if (prefValue == null) {
            throw new IllegalArgumentException("请提供有效的偏好内容。");
        }
        String value = prefValue.strip();
        if (value.isEmpty() || value.length() > MAX_VALUE_LENGTH) {
            throw new IllegalArgumentException("请提供有效的偏好内容。");
        }
        return value;
    }

    private static StudyPreferenceView view(UserStudyPreference row) {
        return new StudyPreferenceView(row.getId(), row.getPrefKey(), row.getPrefValue(),
                Boolean.TRUE.equals(row.getConfirmed()), formatTime(row.getUpdatedAt()));
    }

    private static String formatTime(LocalDateTime time) {
        return time == null ? null : time.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    public record StudyPreferenceView(Long id, String prefKey, String prefValue, boolean confirmed, String updatedAt) {
    }
}
