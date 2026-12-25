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
    void keepsReferencedImagesRegardlessOfFilenameOrDimensionsAndDeduplicatesByContent() throws IOException {
        byte[] bytes = png(20, 20);
        String markdown = """
                ![a](assets/keep.png)
                ![b](assets/logo.png)
                ![c](assets/copy.png)
                ![d](assets/tiny.png)
                """;

        ProcessedContent result = new ArchiveContentProcessor().process(7L, markdown, Map.of(
                "assets/keep.png", bytes,
                "assets/logo.png", bytes,
                "assets/copy.png", bytes,
                "assets/tiny.png", png(20, 20, 8)));

        assertThat(result.keptImages()).hasSize(2);
        assertThat(result.keptImages().get(0).aliases()).containsExactly("assets/logo.png", "assets/copy.png");
        assertThat(result.droppedImages()).isEmpty();
        assertThat(result.rewrittenMarkdown()).contains(
                "(materials/7/assets/keep.png)", "(materials/7/assets/tiny.png)");
        assertThat(result.rewrittenMarkdown().lines().filter(line -> line.contains("keep.png")).count()).isEqualTo(3);
    }

    private byte[] png(int width, int height) throws IOException {
        return png(width, height, 7);
    }

    private byte[] png(int width, int height, int seed) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(seed);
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
