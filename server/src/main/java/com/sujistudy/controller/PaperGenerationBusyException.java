package com.sujistudy.controller;

final class PaperGenerationBusyException extends RuntimeException {
    PaperGenerationBusyException() {
        super("正在生成模拟卷，请稍候");
    }
}
