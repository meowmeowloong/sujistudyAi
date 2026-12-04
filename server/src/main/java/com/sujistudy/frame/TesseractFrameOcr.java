package com.sujistudy.frame;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
@ConditionalOnProperty(name = "SUJISTUDY_FRAME_OCR", havingValue = "tesseract")
public class TesseractFrameOcr implements FrameOcr {
    private final String tesseract;
    private final String lang;
    private final String tessdataDir;

    public TesseractFrameOcr(@Value("${SUJISTUDY_TESSERACT_PATH:tesseract}") String tesseract,
                             @Value("${SUJISTUDY_TESSERACT_LANG:chi_sim+eng}") String lang,
                             @Value("${SUJISTUDY_TESSDATA_DIR:}") String tessdataDir) {
        this.tesseract = tesseract;
        this.lang = lang;
        this.tessdataDir = tessdataDir;
    }

    @Override
    public String recognize(Path image) {
        List<String> command = new ArrayList<>(List.of(tesseract, image.toString(), "stdout", "-l", lang, "--psm", "6"));
        if (!tessdataDir.isBlank()) {
            command.addAll(List.of("--tessdata-dir", tessdataDir));
        }
        return FfmpegFrameExtractor.runCommand(command, image.toAbsolutePath().getParent());
    }
}
