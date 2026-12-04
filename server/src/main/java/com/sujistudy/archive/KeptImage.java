package com.sujistudy.archive;

public record KeptImage(String originalRef, String objectKey, String filename,
                        Integer width, Integer height, long sizeBytes) {
}
