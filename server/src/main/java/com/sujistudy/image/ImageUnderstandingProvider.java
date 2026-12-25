package com.sujistudy.image;

public interface ImageUnderstandingProvider {
    ImageDescription describe(byte[] imageBytes, String contentType);

    default ImageDescription describe(byte[] imageBytes, String contentType, String prompt) {
        return describe(imageBytes, contentType);
    }
}
