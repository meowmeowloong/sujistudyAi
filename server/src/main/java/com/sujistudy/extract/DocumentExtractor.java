package com.sujistudy.extract;

import java.io.InputStream;
import java.util.List;

public interface DocumentExtractor {

    default List<ExtractedBlock> extract(InputStream in) {
        return extractWithPageCount(in).blocks();
    }

    Extraction extractWithPageCount(InputStream in);

    record Extraction(List<ExtractedBlock> blocks, int pageCount) {
    }
}
