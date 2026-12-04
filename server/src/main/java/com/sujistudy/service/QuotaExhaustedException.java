package com.sujistudy.service;

public class QuotaExhaustedException extends RuntimeException {

    public QuotaExhaustedException() {
        super("今日免费额度已用完，请在设置中填写自己的 API Key");
    }
}
