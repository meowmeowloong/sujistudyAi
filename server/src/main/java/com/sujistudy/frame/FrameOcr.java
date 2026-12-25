package com.sujistudy.frame;

import java.nio.file.Path;

public interface FrameOcr {
    String recognize(Path image);

    default String recognize(Path image, String prompt) {
        return recognize(image);
    }
}
