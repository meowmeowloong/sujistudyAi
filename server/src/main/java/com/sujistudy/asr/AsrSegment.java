package com.sujistudy.asr;

public record AsrSegment(long startMs, long endMs, String text, String speaker) {}
