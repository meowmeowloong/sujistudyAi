package com.sujistudy.ilearn;

public class IlearnSessionExpiredException extends RuntimeException {

    public IlearnSessionExpiredException(String message) {
        super(message);
    }

    public IlearnSessionExpiredException(String message, Throwable cause) {
        super(message, cause);
    }
}
