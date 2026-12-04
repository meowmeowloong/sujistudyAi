package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.asr.AsrProvider;
import com.sujistudy.asr.AsrSegment;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class VideoTranscriptionService {
    private final MaterialMapper materialMapper;
    private final VideoSegmentMapper segmentMapper;
    private final AsrProvider asrProvider;
    private final StorageProvider storageProvider;

    public VideoTranscriptionService(MaterialMapper materialMapper, VideoSegmentMapper segmentMapper,
                                     AsrProvider asrProvider, StorageProvider storageProvider) {
        this.materialMapper = materialMapper;
        this.segmentMapper = segmentMapper;
        this.asrProvider = asrProvider;
        this.storageProvider = storageProvider;
    }

    @Transactional
    public TranscriptionResult transcribe(Long materialId) {
        long started = System.nanoTime();
        Material material = requireMaterial(materialId);
        if (material.getMaterialType() != MaterialType.VIDEO) {
            throw new IllegalArgumentException("只有视频材料可以转写");
        }
        if (material.getObjectKey() == null || material.getObjectKey().isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        Long previousUserId = UserContext.current();
        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
        try {
            if (previousUserId == null && material.getUserId() != null) {
                UserContext.set(material.getUserId());
            }
            List<AsrSegment> segments;
            try (InputStream audio = storageProvider.getObject(material.getObjectKey())) {
                segments = asrProvider.transcribe(audio);
            }
            Integer durationSec = replaceSegments(material, segments);
            return new TranscriptionResult(materialId, segments.size(), durationSec,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (IOException e) {
            throw new IllegalStateException("读取视频失败", e);
        } finally {
            UserContext.set(previousUserId, previousOwnKeyRequired);
        }
    }

    public boolean hasSegments(Long materialId) {
        return segmentMapper.exists(Wrappers.<VideoSegment>lambdaQuery().eq(VideoSegment::getMaterialId, materialId));
    }

    @Transactional
    public void saveImportedSegments(Long materialId, List<AsrSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return;
        }
        // 与重新上传和删除材料按相同顺序锁定材料行与字幕段。
        Material material = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getId, materialId).last("FOR UPDATE"));
        if (material == null) {
            throw new IllegalArgumentException("材料不存在");
        }
        if (material.getMaterialType() != MaterialType.VIDEO) {
            throw new IllegalArgumentException("只有视频材料可以导入字幕");
        }
        replaceSegments(material, segments);
    }

    public List<VideoSegment> listSegments(Long materialId) {
        requireMaterial(materialId);
        return segmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                .eq(VideoSegment::getMaterialId, materialId)
                .orderByAsc(VideoSegment::getStartMs));
    }

    private Integer replaceSegments(Material material, List<AsrSegment> segments) {
        Long materialId = material.getId();
        segmentMapper.delete(Wrappers.<VideoSegment>lambdaQuery().eq(VideoSegment::getMaterialId, materialId));
        long maxEndMs = 0;
        for (AsrSegment segment : segments) {
            VideoSegment row = new VideoSegment();
            row.setMaterialId(materialId);
            row.setStartMs(segment.startMs());
            row.setEndMs(segment.endMs());
            row.setText(segment.text());
            row.setSpeaker(segment.speaker());
            segmentMapper.insert(row);
            maxEndMs = Math.max(maxEndMs, segment.endMs());
        }

        Integer durationSec = material.getDurationSec();
        if (!segments.isEmpty()) {
            durationSec = Math.toIntExact(maxEndMs / 1000 + (maxEndMs % 1000 == 0 ? 0 : 1));
            Material update = new Material();
            update.setId(materialId);
            update.setDurationSec(durationSec);
            materialMapper.updateById(update);
        }
        return durationSec;
    }

    private Material requireMaterial(Long materialId) {
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new IllegalArgumentException("材料不存在");
        }
        return material;
    }

    public record TranscriptionResult(Long materialId, int segmentCount, Integer durationSec, long elapsedMs) {}
}
