package com.sujistudy.image;

public interface ImageUnderstandingProvider {
    ImageDescription describe(byte[] imageBytes, String contentType);
}
