package com.sujistudy.ilearn;

public record LoginResult(
        String status,
        String message,
        IlearnSessionView session
) {
}
