package com.sujistudy.harness;

public record StartResult(String runId, String status, String errorType) {

    public StartResult(String runId, String status) {
        this(runId, status, null);
    }
}
