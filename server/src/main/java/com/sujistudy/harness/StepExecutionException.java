package com.sujistudy.harness;

import com.sujistudy.llm.LlmSupport;

public class StepExecutionException extends RuntimeException {

    public enum ErrorType {
        TRANSIENT,
        DETERMINISTIC
    }

    public static final String TRANSIENT = ErrorType.TRANSIENT.name();
    public static final String DETERMINISTIC = ErrorType.DETERMINISTIC.name();

    private final AgentRole role;
    private final ErrorType errorType;
    private final boolean retryable;

    public StepExecutionException(AgentRole role, Throwable cause) {
        this(role, cause, LlmSupport.isTransient(cause) ? ErrorType.TRANSIENT : ErrorType.DETERMINISTIC);
    }

    public StepExecutionException(AgentRole role, Throwable cause, boolean retryable) {
        this(role, cause, retryable ? ErrorType.TRANSIENT : ErrorType.DETERMINISTIC);
    }

    public StepExecutionException(AgentRole role, Throwable cause, ErrorType errorType) {
        super(role + ": " + (cause == null ? "" : cause.getMessage()), cause);
        this.role = role;
        this.errorType = errorType == null ? ErrorType.DETERMINISTIC : errorType;
        this.retryable = this.errorType == ErrorType.TRANSIENT;
    }

    public AgentRole role() {
        return role;
    }

    public ErrorType classification() {
        return errorType;
    }

    public String errorType() {
        return errorType.name();
    }

    public boolean retryable() {
        return retryable;
    }
}
