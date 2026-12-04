package com.sujistudy.frame;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.frame.VideoFrameExtractor.Frame;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.FrameOcrService;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static com.sujistudy.frame.FrameDeduplicatorTest.writePgm;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class FrameOcrServiceTest {
    private static final int SAMPLE_WIDTH = 64;
    private static final int SAMPLE_HEIGHT = 36;
    private static final String PAGE_A = "校园网络连接教学楼与学生宿舍";
    private static final String PAGE_B = "无线信号使用不同频段传输数据";

    private final MaterialMapper materials = mock(MaterialMapper.class);
    private final VideoFrameMapper frames = mock(VideoFrameMapper.class);
    private final VideoFrameExtractor extractor = mock(VideoFrameExtractor.class);
    private final FrameOcr ocr = mock(FrameOcr.class);
    private final StorageProvider storage = mock(StorageProvider.class);
    private final FrameOcrService service = service(false, false, 2);

    @TempDir
    Path samples;

    @Test
    void replacesOldFramesWithNormalizedDistinctTextAndUpdatesDuration() throws IOException {
        Path first = Path.of("first.jpg");
        Path similar = Path.of("similar.jpg");
        Path shortText = Path.of("short.jpg");
        Path distinct = Path.of("distinct.jpg");
        byte[] pixels = new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        stubExtractedVideo(31_001, frame(first, 0, pixels), frame(similar, 10_000, pixels),
                frame(shortText, 20_000, pixels), frame(distinct, 30_000, pixels));
        when(ocr.recognize(first)).thenReturn(
                "  我们身边的网络:   校园网  \nI — BT secee io lil at tal\nRass ser -\nTy egg = Ill | ah n");
        when(ocr.recognize(similar)).thenReturn("我们身边的网络: 校园网\n网 / abcdefghijklmnop");
        when(ocr.recognize(shortText)).thenReturn("中文标题一二三四五六七\nDiscard this long line of noise");
        when(ocr.recognize(distinct)).thenReturn("介绍无线网络的基本工作原理");

        var result = service.extract(1L);

        assertEquals(4, result.extractedFrames());
        assertEquals(2, result.keptFrames());
        assertEquals(32, result.durationSec());
        var inserted = ArgumentCaptor.forClass(VideoFrame.class);
        var order = inOrder(frames);
        order.verify(frames).delete(any());
        order.verify(frames, times(2)).insert(inserted.capture());
        assertEquals(List.of(0L, 30000L), inserted.getAllValues().stream().map(VideoFrame::getTsMs).toList());
        assertEquals("我们身边的网络: 校园网", inserted.getAllValues().get(0).getText());
        var updated = ArgumentCaptor.forClass(Material.class);
        verify(materials).updateById(updated.capture());
        assertEquals(1L, updated.getValue().getId());
        assertEquals(32, updated.getValue().getDurationSec());
    }

    @Test
    void keepsChineseBodyAndDropsMixedLanguageNoise() throws IOException {
        Path image = Path.of("slide.jpg");
        stubExtractedVideo(1_000, frame(image, 0, new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT]));
        String body = "校园网连接教学楼与学生宿舍";
        when(ocr.recognize(image)).thenReturn(body + "\n网络\t  LAN\nTt 时 刊 [四 ri erm | Bee =| al"
                + "\nBP) 和之 | ER | ||");

        assertEquals(1, service.extract(1L).keptFrames());

        var inserted = ArgumentCaptor.forClass(VideoFrame.class);
        verify(frames).insert(inserted.capture());
        assertEquals(body + "\n网络 LAN", inserted.getValue().getText());
    }

    @Test
    void skipsOcrForAnAdjacentDuplicateEvenWithoutTheHashCache() throws IOException {
        byte[] pixels = new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        Frame first = frame(Path.of("first.jpg"), 0, pixels);
        Frame duplicate = frame(Path.of("duplicate.jpg"), 10_000, pixels);
        stubExtractedVideo(20_000, first, duplicate);
        when(ocr.recognize(first.image())).thenReturn(PAGE_A);

        var result = service(true, false, 2).extract(1L);

        assertEquals(2, result.extractedFrames());
        assertEquals(1, result.keptFrames());
        verify(ocr).recognize(first.image());
        verifyNoMoreInteractions(ocr);
        var inserted = ArgumentCaptor.forClass(VideoFrame.class);
        verify(frames).insert(inserted.capture());
        assertEquals(0L, inserted.getValue().getTsMs());
    }

    @ParameterizedTest
    @CsvSource({"true, 1", "true, 2", "false, 2"})
    void storesRepeatedSlidesAtTheirOriginalTimestamps(boolean cacheEnabled, int concurrency) throws IOException {
        byte[] flat = new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        byte[] descending = new byte[flat.length];
        for (int i = 0; i < descending.length; i++) {
            descending[i] = (byte) (252 - (i % SAMPLE_WIDTH) * 4);
        }
        Frame first = frame(Path.of("first.jpg"), 0, flat);
        Frame other = frame(Path.of("other.jpg"), 10_000, descending);
        Frame repeated = frame(Path.of("repeated.jpg"), 20_000, flat);
        stubExtractedVideo(30_000, first, other, repeated);
        when(ocr.recognize(first.image())).thenReturn(PAGE_A);
        when(ocr.recognize(other.image())).thenReturn(PAGE_B);
        when(ocr.recognize(repeated.image())).thenReturn(PAGE_A);

        var result = service(true, cacheEnabled, concurrency).extract(1L);

        assertEquals(3, result.extractedFrames());
        assertEquals(3, result.keptFrames());
        verify(ocr).recognize(first.image());
        verify(ocr).recognize(other.image());
        verify(ocr, times(cacheEnabled ? 0 : 1)).recognize(repeated.image());
        var inserted = ArgumentCaptor.forClass(VideoFrame.class);
        verify(frames, times(3)).insert(inserted.capture());
        assertEquals(List.of(0L, 10_000L, 20_000L), inserted.getAllValues().stream().map(VideoFrame::getTsMs).toList());
        assertEquals(List.of(PAGE_A, PAGE_B, PAGE_A), inserted.getAllValues().stream().map(VideoFrame::getText).toList());
    }

    @Test
    void rejectsNonVideoMaterials() {
        Material material = new Material();
        material.setMaterialType(MaterialType.SLIDE);
        when(materials.selectById(1L)).thenReturn(material);

        assertEquals("只有视频材料可以抽帧", assertThrows(IllegalArgumentException.class,
                () -> service.extract(1L)).getMessage());
        verifyNoInteractions(frames, extractor, ocr, storage);
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void propagatesUserContextToAllOcrWorkers(boolean authenticated) throws IOException {
        Path first = Path.of("first.jpg");
        Path second = Path.of("second.jpg");
        byte[] pixels = new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        Material material = stubExtractedVideo(2_000, frame(first, 0, pixels), frame(second, 1_000, pixels));
        material.setUserId(19L);
        long expectedUser = authenticated ? 21L : 19L;
        Thread caller = Thread.currentThread();
        when(ocr.recognize(any())).thenAnswer(invocation -> {
            assertNotSame(caller, Thread.currentThread());
            assertEquals(expectedUser, UserContext.current());
            assertEquals(authenticated, UserContext.requiresOwnKey());
            return first.equals(invocation.getArgument(0)) ? PAGE_A : PAGE_B;
        });

        try {
            if (authenticated) {
                UserContext.set(21L, true);
            }
            assertEquals(2, service.extract(1L).keptFrames());
            assertEquals(authenticated ? 21L : null, UserContext.current());
            assertEquals(authenticated, UserContext.requiresOwnKey());
        } finally {
            UserContext.clear();
        }
    }

    @Test
    void clearsFallbackContextWhenRecognitionFails() throws IOException {
        Path image = Path.of("slide.jpg");
        Material material = stubExtractedVideo(1_000, frame(image, 0, new byte[SAMPLE_WIDTH * SAMPLE_HEIGHT]));
        material.setUserId(19L);
        when(ocr.recognize(image)).thenAnswer(invocation -> {
            assertEquals(19L, UserContext.current());
            throw new IllegalStateException("识别中断");
        });

        assertThrows(IllegalStateException.class, () -> service.extract(1L));
        assertNull(UserContext.current());
        assertFalse(UserContext.requiresOwnKey());
    }

    private FrameOcrService service(boolean dedupEnabled, boolean cacheEnabled, int concurrency) {
        var deduplicator = new FrameDeduplicator(dedupEnabled, 3.0, 0.01, 8);
        return new FrameOcrService(materials, frames, extractor, deduplicator, ocr, storage, concurrency, cacheEnabled);
    }

    private Frame frame(Path image, long tsMs, byte[] pixels) throws IOException {
        Path sample = writePgm(samples.resolve(image.getFileName() + ".pgm"), SAMPLE_WIDTH, SAMPLE_HEIGHT, pixels);
        return new Frame(image, sample, tsMs);
    }

    private Material stubExtractedVideo(long durationMs, Frame... extracted) {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), VideoFrame.class);
        Material material = new Material();
        material.setMaterialType(MaterialType.VIDEO);
        material.setObjectKey("video");
        when(materials.selectById(1L)).thenReturn(material);
        when(storage.getObject("video")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(extractor.extract(any(), any())).thenReturn(new VideoFrameExtractor.ExtractedFrames(durationMs,
                List.of(extracted)));
        return material;
    }
}
