package com.sujistudy.ilearn;

public record QrLoginPollResult(
        String status,
        String message,
        IlearnSessionView session
) {
}
