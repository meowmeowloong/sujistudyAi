package com.sujistudy.asr;

import java.io.InputStream;
import java.util.List;

public interface AsrProvider {
    List<AsrSegment> transcribe(InputStream audio);
}
