package com.sujistudy.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.model.MaterialType;
import org.apache.poi.sl.usermodel.PictureData;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.awt.geom.Rectangle2D;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PptxImageTextServiceTest {

    private static final long MATERIAL_ID = 7L;
    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
    private final ImageTextRecognizer recognizer = mock(ImageTextRecognizer.class);
    private final PptxImageTextService service = new PptxImageTextService(materialBlockMapper, recognizer);

    @Test
    void skipsNonPastExamMaterials() throws IOException {
        int recognized = service.recognize(MATERIAL_ID,
                pptxWithPictures(List.of(new double[]{400, 300})), MaterialType.LECTURE_PDF);

        assertThat(recognized).isZero();
        verifyNoInteractions(materialBlockMapper, recognizer);
    }

    @Test
    void recognizesOnlyImagesAboveSizeThreshold() throws IOException {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(
                block(0, 1, ""), block(1, 1, "")));
        when(recognizer.recognize(any(), any())).thenReturn(Optional.of("1. 以下哪个协议属于传输层？"));

        int recognized = service.recognize(MATERIAL_ID,
                pptxWithPictures(List.of(new double[]{50, 50}, new double[]{400, 300})), MaterialType.PAST_EXAM);

        assertThat(recognized).isEqualTo(1);
        verify(recognizer, times(1)).recognize(any(), any());
        ArgumentCaptor<MaterialBlock> captor = ArgumentCaptor.forClass(MaterialBlock.class);
        verify(materialBlockMapper).updateById(captor.capture());
        MaterialBlock updated = captor.getValue();
        assertThat(updated.getBlockIndex()).isEqualTo(1);
        assertThat(updated.getBlockType()).isEqualTo("PARAGRAPH");
        assertThat(updated.getText()).isEqualTo("1. 以下哪个协议属于传输层？");
    }

    @Test
    void stopsAfterFortyImagesAndLogsWarning() throws IOException {
        List<MaterialBlock> blocks = IntStream.range(0, 41)
                .mapToObj(index -> block(index, 1, ""))
                .toList();
        when(materialBlockMapper.selectList(any())).thenReturn(blocks);
        when(recognizer.recognize(any(), any())).thenReturn(Optional.of("1. 题干"));

        Logger logger = (Logger) LoggerFactory.getLogger(PptxImageTextService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(service.recognize(MATERIAL_ID, pptxWithPictures(Collections.nCopies(41, new double[]{400, 300})),
                    MaterialType.PAST_EXAM)).isEqualTo(40);
        } finally {
            logger.detachAppender(appender);
        }

        verify(recognizer, times(40)).recognize(any(), any());
        assertThat(appender.list).anySatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("40"));
    }

    @Test
    void keepsImageBlocksWhenRecognitionReturnsNothingOrFails() throws IOException {
        MaterialBlock emptyBlock = block(0, 1, "");
        MaterialBlock failedBlock = block(1, 1, "");
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(emptyBlock, failedBlock));
        when(recognizer.recognize(any(), any()))
                .thenReturn(Optional.empty())
                .thenThrow(new IllegalStateException("vision down"));

        int recognized = service.recognize(MATERIAL_ID,
                pptxWithPictures(List.of(new double[]{400, 300}, new double[]{400, 300})), MaterialType.PAST_EXAM);

        assertThat(recognized).isZero();
        assertThat(emptyBlock.getBlockType()).isEqualTo("IMAGE");
        assertThat(emptyBlock.getText()).isEmpty();
        assertThat(failedBlock.getBlockType()).isEqualTo("IMAGE");
        assertThat(failedBlock.getText()).isEmpty();
        verify(materialBlockMapper, never()).updateById(any(MaterialBlock.class));
    }

    @Test
    void doesNotRecognizeAlreadyFilledBlocksAgain() throws IOException {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(block(0, 1, "")), List.of());
        when(recognizer.recognize(any(), any())).thenReturn(Optional.of("1. 题干"));
        byte[] pptx = pptxWithPictures(List.of(new double[]{400, 300}));

        assertThat(service.recognize(MATERIAL_ID, pptx, MaterialType.PAST_EXAM)).isEqualTo(1);
        assertThat(service.recognize(MATERIAL_ID, pptx, MaterialType.PAST_EXAM)).isZero();
        verify(recognizer, times(1)).recognize(any(), any());
    }

    @Test
    void skipsPageOnSecondRunWhenRemainingImageBlocksDoNotMatchPictures() throws IOException {
        MaterialBlock first = block(0, 1, "");
        MaterialBlock second = block(1, 1, "");
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(first, second), List.of(second));
        when(recognizer.recognize(any(), any()))
                .thenReturn(Optional.of("1. 第一题"))
                .thenThrow(new IllegalStateException("vision down"));
        byte[] pptx = pptxWithPictures(List.of(new double[]{400, 300}, new double[]{400, 300}));

        assertThat(service.recognize(MATERIAL_ID, pptx, MaterialType.PAST_EXAM)).isEqualTo(1);
        assertThat(first.getBlockType()).isEqualTo("PARAGRAPH");
        assertThat(second.getBlockType()).isEqualTo("IMAGE");
        assertThat(second.getText()).isEmpty();

        assertThat(service.recognize(MATERIAL_ID, pptx, MaterialType.PAST_EXAM)).isZero();
        verify(recognizer, times(2)).recognize(any(), any());
        assertThat(second.getBlockType()).isEqualTo("IMAGE");
        assertThat(second.getText()).isEmpty();
    }

    @Test
    void skipsPageWhenPictureCountDoesNotMatchImageBlocks() throws IOException {
        when(materialBlockMapper.selectList(any())).thenReturn(List.of(block(0, 1, "")));

        Logger logger = (Logger) LoggerFactory.getLogger(PptxImageTextService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(service.recognize(MATERIAL_ID,
                    pptxWithPictures(List.of(new double[]{400, 300}, new double[]{400, 300})),
                    MaterialType.PAST_EXAM)).isZero();
        } finally {
            logger.detachAppender(appender);
        }

        verify(recognizer, never()).recognize(any(), any());
        assertThat(appender.list).anySatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("不一致"));
    }

    private static byte[] pptxWithPictures(List<double[]> anchors) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XMLSlideShow slideShow = new XMLSlideShow()) {
            XSLFSlide slide = slideShow.createSlide();
            XSLFPictureData pictureData = slideShow.addPicture(PNG_BYTES, PictureData.PictureType.PNG);
            double top = 0;
            for (double[] size : anchors) {
                XSLFPictureShape picture = slide.createPicture(pictureData);
                picture.setAnchor(new Rectangle2D.Double(0, top, size[0], size[1]));
                top += size[1];
            }
            slideShow.write(bytes);
        }
        return bytes.toByteArray();
    }

    private static MaterialBlock block(int blockIndex, int slideNo, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(MATERIAL_ID);
        block.setBlockType("IMAGE");
        block.setBlockIndex(blockIndex);
        block.setSlideNo(slideNo);
        block.setText(text);
        return block;
    }
}
