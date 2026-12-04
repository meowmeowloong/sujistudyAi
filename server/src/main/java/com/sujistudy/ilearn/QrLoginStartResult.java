package com.sujistudy.ilearn;

public record QrLoginStartResult(
        String uuid,
        String qrUrl,
        int expiresInSeconds
) {
}
