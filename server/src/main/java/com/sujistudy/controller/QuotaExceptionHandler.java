package com.sujistudy.controller;

import com.sujistudy.service.QuotaExhaustedException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class QuotaExceptionHandler {

    @ExceptionHandler(QuotaExhaustedException.class)
    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    public Map<String, String> quotaExhausted(QuotaExhaustedException exception) {
        return Map.of("error", exception.getMessage(), "code", "QUOTA_EXHAUSTED");
    }
}
