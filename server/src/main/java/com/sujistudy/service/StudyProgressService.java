package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointProgressMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
public class StudyProgressService {

    private final PackPointProgressMapper packPointProgressMapper;
    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;

    public StudyProgressService(PackPointProgressMapper packPointProgressMapper, PackMapper packMapper,
                                PackPointMapper packPointMapper) {
        this.packPointProgressMapper = packPointProgressMapper;
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
    }

    public StudyProgressView getProgress(String runId, Long userId) {
        List<Long> masteredPointIds = packPointProgressMapper.listMasteredPointIds(userId, runId);
        return new StudyProgressView(runId, masteredPointIds == null ? List.of() : masteredPointIds);
    }

    @Transactional
    public PointMasteryResult setPointMastery(String runId, Long pointId, Long userId, boolean mastered) {
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (pack == null) {
            throw new MaterialNotFoundException("复习笔记不存在");
        }
        PackPoint point = packPointMapper.selectById(pointId);
        if (point == null || !Objects.equals(point.getPackId(), pack.getId())) {
            throw new MaterialNotFoundException("考点不存在");
        }
        packPointProgressMapper.upsert(userId, runId, pointId, mastered ? 1 : 0);
        return new PointMasteryResult(runId, pointId, mastered, getProgress(runId, userId).masteredPointIds());
    }

    public record StudyProgressView(String runId, List<Long> masteredPointIds) {
        public StudyProgressView {
            masteredPointIds = masteredPointIds == null ? List.of() : List.copyOf(masteredPointIds);
        }
    }

    public record PointMasteryResult(String runId, Long pointId, boolean mastered, List<Long> masteredPointIds) {
        public PointMasteryResult {
            masteredPointIds = masteredPointIds == null ? List.of() : List.copyOf(masteredPointIds);
        }
    }
}
