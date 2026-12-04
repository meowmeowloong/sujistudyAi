package com.sujistudy.frame;

import java.nio.file.Path;
import java.util.List;

public interface VideoFrameExtractor {
    ExtractedFrames extract(Path video, Path workDir);

    record Frame(Path image, Path sample, long tsMs) {}
    record ExtractedFrames(long durationMs, List<Frame> frames) {}
}
