package com.sujistudy.ilearn;

public record CaptchaImage(
        byte[] bytes,
        String contentType
) {
}
