package com.sujistudy.llm;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

public final class LlmTraceCollector {

    public static final int PROMPT_SNIPPET_LIMIT = 500;

    private static final ThreadLocal<LlmTraceCollector> CURRENT = new ThreadLocal<>();
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b");
    private static final Pattern AWS_KEY = Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b");
    private static final Pattern SK_KEY = Pattern.compile("\\bsk-[A-Za-z0-9_-]{4,}");
    private static final Pattern GENERIC_SECRET = Pattern.compile(
            "(?i)\\b(api[_-]?key|access[_-]?token|secret|password)\\b\\s*[:=]\\s*[\"']?[^\\s\"',;}]+");

    private final String role;
    private final AtomicInteger promptTokens = new AtomicInteger();
    private final AtomicInteger completionTokens = new AtomicInteger();
    private final AtomicInteger totalTokens = new AtomicInteger();
    private volatile String modelName;
    private volatile boolean fallbackUsed;
    private volatile String promptSnippet;

    public LlmTraceCollector(String role) {
        this.role = role;
    }

    public static LlmTraceCollector start(String role) {
        LlmTraceCollector collector = new LlmTraceCollector(role);
        CURRENT.set(collector);
        return collector;
    }

    public static LlmTraceCollector current() {
        return CURRENT.get();
    }

    public static void set(LlmTraceCollector collector) {
        if (collector == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(collector);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    public String role() {
        return role;
    }

    public void capturePrompt(String prompt) {
        if (prompt == null || prompt.isBlank() || promptSnippet != null) {
            return;
        }
        synchronized (this) {
            if (promptSnippet == null) {
                promptSnippet = sanitizePrompt(prompt);
            }
        }
    }

    public void recordResponse(String modelName, boolean fallbackUsed, ChatResponse response) {
        if (fallbackUsed) {
            this.fallbackUsed = true;
        }
        if (modelName != null && !modelName.isBlank()) {
            this.modelName = modelName.strip();
        }
        if (response == null) {
            return;
        }
        TokenUsage usage = response.tokenUsage();
        if (usage == null) {
            return;
        }
        int input = usage.inputTokenCount() == null ? 0 : Math.max(0, usage.inputTokenCount());
        int output = usage.outputTokenCount() == null ? 0 : Math.max(0, usage.outputTokenCount());
        int total = usage.totalTokenCount() == null ? input + output : Math.max(0, usage.totalTokenCount());
        promptTokens.addAndGet(input);
        completionTokens.addAndGet(output);
        totalTokens.addAndGet(total);
    }

    public String modelName() {
        return modelName;
    }

    public boolean fallbackUsed() {
        return fallbackUsed;
    }

    public String promptSnippet() {
        return promptSnippet;
    }

    public int promptTokens() {
        return promptTokens.get();
    }

    public int completionTokens() {
        return completionTokens.get();
    }

    public int totalTokens() {
        return totalTokens.get();
    }

    public static String sanitizePrompt(String prompt) {
        if (prompt == null) {
            return null;
        }
        String sanitized = BEARER.matcher(prompt).replaceAll("Bearer ***");
        sanitized = JWT.matcher(sanitized).replaceAll("***");
        sanitized = AWS_KEY.matcher(sanitized).replaceAll("***");
        sanitized = SK_KEY.matcher(sanitized).replaceAll("sk-***");
        sanitized = GENERIC_SECRET.matcher(sanitized).replaceAll("$1=***");
        return truncate(sanitized, PROMPT_SNIPPET_LIMIT);
    }

    private static String truncate(String value, int limit) {
        if (value == null || value.codePointCount(0, value.length()) <= limit) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }
}
