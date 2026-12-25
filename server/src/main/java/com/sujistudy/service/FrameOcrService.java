package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.frame.FrameDeduplicator;
import com.sujistudy.frame.FrameDeduplicator.HashedFrame;
import com.sujistudy.frame.FrameOcr;
import com.sujistudy.frame.VideoFrameExtractor;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class FrameOcrService {
    private static final Logger LOGGER = LoggerFactory.getLogger(FrameOcrService.class);
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern CJK_IDEOGRAPH = Pattern.compile("[\\u4e00-\\u9fff]");

    private final MaterialMapper materialMapper;
    private final VideoFrameMapper frameMapper;
    private final VideoFrameExtractor extractor;
    private final FrameDeduplicator deduplicator;
    private final FrameOcr ocr;
    private final StorageProvider storage;
    private final int concurrency;
    private final boolean globalCacheEnabled;
    private TransactionTemplate transactionTemplate;

    public FrameOcrService(MaterialMapper materialMapper, VideoFrameMapper frameMapper,
                           VideoFrameExtractor extractor, FrameDeduplicator deduplicator,
                           FrameOcr ocr, StorageProvider storage,
                           @Value("${SUJISTUDY_FRAME_CONCURRENCY:2}") int concurrency,
                           @Value("${SUJISTUDY_FRAME_DEDUP_GLOBAL_CACHE:true}") boolean globalCacheEnabled) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("Frame OCR concurrency must be positive");
        }
        this.materialMapper = materialMapper;
        this.frameMapper = frameMapper;
        this.extractor = extractor;
        this.deduplicator = deduplicator;
        this.ocr = ocr;
        this.storage = storage;
        this.concurrency = concurrency;
        this.globalCacheEnabled = globalCacheEnabled;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    public FrameOcrResult extract(Long materialId) {
        long started = System.nanoTime();
        Material material = requireMaterial(materialId);
        if (material.getMaterialType() != MaterialType.VIDEO) {
            throw new IllegalArgumentException("只有视频材料可以抽帧");
        }
        if (material.getObjectKey() == null || material.getObjectKey().isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        Long previousUserId = UserContext.current();
        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
        Path workDir = null;
        try {
            if (previousUserId == null && material.getUserId() != null) {
                UserContext.set(material.getUserId());
            }
            workDir = Files.createTempDirectory("sujistudy-frames-");
            Path video = workDir.resolve("video");
            try (var input = storage.getObject(material.getObjectKey())) {
                Files.copy(input, video);
            }
            var extracted = extractor.extract(video, workDir);
            List<HashedFrame> selected = deduplicator.select(extracted.frames());
            LOGGER.info("Frame OCR candidates selected materialId={} extracted={} candidates={}",
                    materialId, extracted.frames().size(), selected.size());
            List<VideoFrame> kept = recognizeFrames(materialId, selected);
            LOGGER.info("Frame OCR recognition completed materialId={} kept={} elapsedMs={}",
                    materialId, kept.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            long durationMs = extracted.durationMs();
            int durationSec = Math.toIntExact(durationMs / 1000 + (durationMs % 1000 == 0 ? 0 : 1));

            Runnable persistFrames = () -> {
                Material update = new Material();
                update.setId(materialId);
                update.setDurationSec(durationSec);
                materialMapper.updateById(update);
                frameMapper.delete(Wrappers.<VideoFrame>lambdaQuery().eq(VideoFrame::getMaterialId, materialId));
                for (VideoFrame frame : kept) {
                    frameMapper.insert(frame);
                }
            };
            if (transactionTemplate != null) {
                transactionTemplate.executeWithoutResult(status -> persistFrames.run());
            } else {
                persistFrames.run();
            }
            return new FrameOcrResult(materialId, extracted.frames().size(), kept.size(), durationSec,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (IOException e) {
            throw new IllegalStateException("Unable to prepare video for frame extraction", e);
        } finally {
            UserContext.set(previousUserId, previousOwnKeyRequired);
            if (workDir != null) {
                try {
                    FileSystemUtils.deleteRecursively(workDir);
                } catch (IOException e) {
                    LOGGER.warn("Unable to remove frame extraction directory {}", workDir, e);
                }
            }
        }
    }

    public List<VideoFrame> listFrames(Long materialId) {
        requireMaterial(materialId);
        return frameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                .eq(VideoFrame::getMaterialId, materialId).orderByAsc(VideoFrame::getTsMs));
    }

    private Material requireMaterial(Long materialId) {
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new IllegalArgumentException("材料不存在");
        }
        return material;
    }

    private List<VideoFrame> recognizeFrames(Long materialId, List<HashedFrame> frames) {
        Long userId = UserContext.current();
        boolean ownKeyRequired = UserContext.requiresOwnKey();
        var pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<VideoFrame> kept = new ArrayList<>();
            Map<Long, Future<String>> cachedOcr = new HashMap<>();
            String previous = "";
            // 滑动窗口提交，避免一次性把全部帧的结果压在堆里。
            int window = Math.max(1, concurrency) * 2;
            for (int start = 0; start < frames.size(); start += window) {
                int end = Math.min(start + window, frames.size());
                List<Future<String>> batch = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    HashedFrame frame = frames.get(i);
                    Callable<String> recognize = () -> {
                        Long previousUserId = UserContext.current();
                        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
                        try {
                            UserContext.set(userId, ownKeyRequired);
                            return ocr.recognize(frame.frame().image());
                        } finally {
                            UserContext.set(previousUserId, previousOwnKeyRequired);
                        }
                    };
                    batch.add(globalCacheEnabled
                            ? cachedOcr.computeIfAbsent(frame.hash(), hash -> pool.submit(recognize))
                            : pool.submit(recognize));
                }
                for (int i = start; i < end; i++) {
                    String text = batch.get(i - start).get().lines()
                            .map(line -> WHITESPACE.matcher(line).replaceAll(" ").trim())
                            .filter(FrameOcrService::hasEnoughChineseText)
                            .collect(Collectors.joining("\n"));
                    if (text.length() < 12 || similarity(previous, text) >= 0.85) {
                        continue;
                    }
                    VideoFrame frame = new VideoFrame();
                    frame.setMaterialId(materialId);
                    frame.setTsMs(frames.get(i).frame().tsMs());
                    frame.setText(text);
                    kept.add(frame);
                    previous = text;
                }
            }
            return kept;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Frame OCR was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Frame OCR failed: " + e.getCause().getMessage(), e.getCause());
        } finally {
            pool.shutdownNow();
            boolean interrupted = Thread.interrupted();
            try {
                while (!pool.isTerminated()) {
                    try {
                        pool.awaitTermination(1, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static double similarity(String a, String b) {
        if (a.equals(b)) {
            return 1.0;
        }
        Set<String> left = bigrams(a);
        Set<String> right = bigrams(b);
        long intersection = left.stream().filter(right::contains).count();
        long union = left.size() + (long) right.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }

    private static boolean hasEnoughChineseText(String normalizedLine) {
        long chineseCharacters = CJK_IDEOGRAPH.matcher(normalizedLine).results().count();
        return chineseCharacters >= 2
                && chineseCharacters >= 0.4 * normalizedLine.codePoints().filter(character -> character != ' ').count();
    }

    private static Set<String> bigrams(String text) {
        int[] characters = text.codePoints().toArray();
        Set<String> pairs = new HashSet<>();
        for (int i = 0; i + 1 < characters.length; i++) {
            pairs.add(new String(characters, i, 2));
        }
        return pairs;
    }

    public record FrameOcrResult(Long materialId, int extractedFrames, int keptFrames, Integer durationSec,
                                 long elapsedMs) {}
}
