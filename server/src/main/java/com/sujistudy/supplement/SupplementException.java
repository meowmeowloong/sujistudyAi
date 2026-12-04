package com.sujistudy.supplement;

public final class SupplementException extends IllegalStateException {
    public SupplementException(String message) {
        super(message);
    }

    public SupplementException(String message, Throwable cause) {
        super(message, cause);
    }
}
