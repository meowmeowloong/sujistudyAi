package com.sujistudy.frame;

import java.nio.file.Path;

public interface FrameOcr {
    String recognize(Path image);
}
