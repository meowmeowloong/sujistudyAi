package com.sujistudy.extract;

import org.apache.poi.sl.usermodel.PictureData;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.junit.jupiter.api.Test;

import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PptxDocumentExtractorTest {

    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    @Test
    void extractsTextFromFirstSlide() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XMLSlideShow slideShow = new XMLSlideShow()) {
            slideShow.createSlide().createTextBox().setText("Slide text");
            slideShow.write(bytes);
        }

        List<ExtractedBlock> blocks = new PptxDocumentExtractor().extract(
                new ByteArrayInputStream(bytes.toByteArray()));

        assertThat(blocks).anySatisfy(block -> {
            assertThat(block.text()).isEqualTo("Slide text");
            assertThat(block.slideNo()).isEqualTo(1);
        });
    }

    @Test
    void emitsEmptyImageBlocksInShapeOrder() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XMLSlideShow slideShow = new XMLSlideShow()) {
            XSLFSlide slide = slideShow.createSlide();
            slide.createTextBox().setText("before");
            XSLFPictureData pictureData = slideShow.addPicture(PNG_BYTES, PictureData.PictureType.PNG);
            XSLFPictureShape picture = slide.createPicture(pictureData);
            picture.setAnchor(new Rectangle2D.Double(0, 0, 400, 300));
            slide.createTextBox().setText("after");
            slideShow.write(bytes);
        }

        List<ExtractedBlock> blocks = new PptxDocumentExtractor().extract(
                new ByteArrayInputStream(bytes.toByteArray()));

        assertThat(blocks).hasSize(3);
        assertThat(blocks.get(0).blockType()).isEqualTo("PARAGRAPH");
        assertThat(blocks.get(0).text()).isEqualTo("before");
        assertThat(blocks.get(1).blockType()).isEqualTo("IMAGE");
        assertThat(blocks.get(1).text()).isEmpty();
        assertThat(blocks.get(1).slideNo()).isEqualTo(1);
        assertThat(blocks.get(1).blockIndex()).isEqualTo(1);
        assertThat(blocks.get(2).blockType()).isEqualTo("PARAGRAPH");
        assertThat(blocks.get(2).text()).isEqualTo("after");
    }
}
