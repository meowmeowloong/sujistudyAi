package com.sujistudy.asr;

import java.nio.file.Path;
import java.util.List;

public interface AudioSlicer {
    PreparedAudio prepare(Path audioFile, Path workDir);

    record PreparedAudio(List<Chunk> chunks) {}
    record Chunk(Path file, long startMs, long endMs, List<Utterance> utterances) {}
    record Utterance(Path file, long startMs, long endMs) {}
}
