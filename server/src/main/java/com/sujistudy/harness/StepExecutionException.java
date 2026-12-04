package com.sujistudy.harness;

public class StepExecutionException extends RuntimeException {

    private final AgentRole role;

    public StepExecutionException(AgentRole role, Throwable cause) {
        super(role + ": " + (cause == null ? "" : cause.getMessage()), cause);
        this.role = role;
    }

    public AgentRole role() {
        return role;
    }
}
