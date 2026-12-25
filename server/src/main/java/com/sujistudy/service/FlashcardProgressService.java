package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackFlashcardProgress;
import com.sujistudy.mapper.PackFlashcardProgressMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class FlashcardProgressService {

    private static final Set<String> INTERVAL_TAGS = Set.of("TODAY", "THREE_DAYS", "SEVEN_DAYS");
    private static final int MAX_CARD_KEY_LENGTH = 96;
    private static final DateTimeFormatter ISO_TIME = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final PackFlashcardProgressMapper progressMapper;
    private final PackMapper packMapper;

    public FlashcardProgressService(PackFlashcardProgressMapper progressMapper, PackMapper packMapper) {
        this.progressMapper = progressMapper;
        this.packMapper = packMapper;
    }

    public FlashcardProgressList list(String runId, Long userId) {
        return new FlashcardProgressList(runId, toItems(progressMapper.listByRun(userId, runId)));
    }

    @Transactional
    public FlashcardSaveResult save(String runId, Long userId, String cardKey, String intervalTag) {
        String normalizedKey = validateCardKey(cardKey);
        String normalizedInterval = validateIntervalTag(intervalTag);
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (pack == null) {
            throw new MaterialNotFoundException("复习笔记不存在");
        }
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime nextReviewAt = switch (normalizedInterval) {
            case "TODAY" -> now;
            case "THREE_DAYS" -> now.plusDays(3);
            case "SEVEN_DAYS" -> now.plusDays(7);
            default -> throw new IllegalArgumentException("复习间隔无效");
        };
        progressMapper.upsert(userId, runId, normalizedKey, normalizedInterval, nextReviewAt);
        List<FlashcardProgressItem> items = toItems(progressMapper.listByRun(userId, runId));
        FlashcardProgressItem item = items.stream()
                .filter(candidate -> Objects.equals(candidate.cardKey(), normalizedKey))
                .findFirst()
                .orElseGet(() -> new FlashcardProgressItem(normalizedKey, normalizedInterval,
                        format(nextReviewAt), format(now)));
        return new FlashcardSaveResult(runId, item, items);
    }

    private static String validateCardKey(String cardKey) {
        if (cardKey == null || cardKey.isBlank()) {
            throw new IllegalArgumentException("闪卡标识不能为空");
        }
        if (cardKey.length() > MAX_CARD_KEY_LENGTH) {
            throw new IllegalArgumentException("闪卡标识长度不能超过 96");
        }
        return cardKey;
    }

    private static String validateIntervalTag(String intervalTag) {
        if (intervalTag == null || !INTERVAL_TAGS.contains(intervalTag)) {
            throw new IllegalArgumentException("复习间隔无效");
        }
        return intervalTag;
    }

    private static List<FlashcardProgressItem> toItems(List<PackFlashcardProgress> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(Objects::nonNull)
                .map(row -> new FlashcardProgressItem(row.getCardKey(), row.getIntervalTag(),
                        format(row.getNextReviewAt()), format(row.getUpdatedAt())))
                .toList();
    }

    private static String format(LocalDateTime value) {
        return value == null ? null : value.format(ISO_TIME);
    }

    public record FlashcardProgressItem(String cardKey, String intervalTag, String nextReviewAt, String updatedAt) {
    }

    public record FlashcardProgressList(String runId, List<FlashcardProgressItem> items) {
        public FlashcardProgressList {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record FlashcardSaveResult(String runId, FlashcardProgressItem item,
                                      List<FlashcardProgressItem> items) {
        public FlashcardSaveResult {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
