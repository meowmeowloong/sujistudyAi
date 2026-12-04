package com.sujistudy.assistant;

public final class AssistantException extends IllegalStateException {
    public AssistantException(String message) {
        super(message);
    }

    public AssistantException(String message, Throwable cause) {
        super(message, cause);
    }
}
