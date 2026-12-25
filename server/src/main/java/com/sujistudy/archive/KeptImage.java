package com.sujistudy.archive;

import java.util.List;

public record KeptImage(String originalRef, String objectKey, String filename,
                        Integer width, Integer height, long sizeBytes, List<String> aliases) {

    public KeptImage(String originalRef, String objectKey, String filename,
                     Integer width, Integer height, long sizeBytes) {
        this(originalRef, objectKey, filename, width, height, sizeBytes, List.of());
    }
}
