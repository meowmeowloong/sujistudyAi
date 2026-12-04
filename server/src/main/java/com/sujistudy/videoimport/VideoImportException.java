package com.sujistudy.videoimport;

public class VideoImportException extends RuntimeException {

    public VideoImportException(String message) {
        super(message);
    }

    public VideoImportException(String message, Throwable cause) {
        super(message, cause);
    }
}
