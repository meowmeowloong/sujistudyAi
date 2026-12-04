package com.sujistudy.archive;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ArchiveContentProcessorTest {

    @Test
    void rewritesKeptImageAndLeavesDroppedLinksUnchanged() throws IOException {
        String markdown = """
                ![a](assets/keep.png)
                ![b](assets/logo.png)
                ![c](assets/tiny.png)
                """;
        byte[] largePng = png(200, 200);
        assertThat(largePng.length).isGreaterThanOrEqualTo(4000);

        ProcessedContent result = new ArchiveContentProcessor().process(7L, markdown, Map.of(
                "assets/keep.png", largePng,
                "assets/logo.png", largePng,
                "assets/tiny.png", png(20, 20)));

        assertThat(result.keptImages()).containsExactly(new KeptImage(
                "assets/keep.png", "materials/7/assets/keep.png", "keep.png", 200, 200, largePng.length));
        assertThat(result.droppedImages()).extracting(DroppedImage::reason)
                .containsExactly("filename", "too-small");
        assertThat(result.rewrittenMarkdown()).contains(
                "(materials/7/assets/keep.png)", "(assets/logo.png)", "(assets/tiny.png)");
    }

    private byte[] png(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(7);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, random.nextInt(0x1000000));
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }
}
