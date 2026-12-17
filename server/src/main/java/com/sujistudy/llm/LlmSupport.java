package com.sujistudy.llm;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import org.springframework.stereotype.Component;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Component
public class LlmSupport {
    private static final Pattern TRANSIENT_MESSAGE = Pattern.compile(
            "(?i).*(\\b429\\b|too many requests|rate[ -]?limit|限流|\\b5\\d\\d\\b|"
                    + "service unavailable|bad gateway|gateway timeout|internal server error|"
                    + "timed? ?out|超时|connection (?:reset|refused|closed)).*");

    private final ChatModelFactory models;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LlmSupport(ChatModelFactory models) {
        this.models = models;
    }

    public String complete(String prompt) {
        ChatModel model = models.current();
        LlmTraceCollector trace = LlmTraceCollector.current();
        if (trace != null) {
            trace.capturePrompt(prompt);
        }
        String role = trace == null ? null : trace.role();
        String roleModel = models.roleModelName(role);
        try {
            ChatResponse response = chat(model, prompt, roleModel);
            recordTrace(trace, response, model, roleModel, false);
            return response.aiMessage().text();
        } catch (Exception primaryError) {
            if (!isTransient(primaryError)) {
                throw new IllegalStateException("LLM 调用失败", primaryError);
            }
            ChatModel fallback = models.fallbackModel();
            if (fallback == null) {
                throw new IllegalStateException("LLM 调用失败", primaryError);
            }
            try {
                String fallbackModel = models.fallbackModelName();
                ChatResponse response = chat(fallback, prompt, null);
                recordTrace(trace, response, fallback, fallbackModel, true);
                return response.aiMessage().text();
            } catch (Exception fallbackError) {
                throw new IllegalStateException("LLM 调用失败", fallbackError);
            }
        }
    }

    private static ChatResponse chat(ChatModel model, String prompt, String modelName) {
        UserMessage message = UserMessage.from(prompt);
        if (modelName == null || modelName.isBlank()) {
            return model.chat(message);
        }
        return model.chat(ChatRequest.builder().messages(message).modelName(modelName).build());
    }

    private static void recordTrace(LlmTraceCollector trace, ChatResponse response, ChatModel model,
                                    String overrideModelName, boolean fallbackUsed) {
        if (trace == null) {
            return;
        }
        String modelName = response == null ? null : response.modelName();
        if (modelName == null || modelName.isBlank()) {
            modelName = overrideModelName;
        }
        if (modelName == null || modelName.isBlank()) {
            modelName = defaultModelName(model);
        }
        trace.recordResponse(modelName, fallbackUsed, response);
    }

    private static String defaultModelName(ChatModel model) {
        try {
            var parameters = model.defaultRequestParameters();
            return parameters == null ? null : parameters.modelName();
        } catch (RuntimeException exception) {
            return null;
        }
    }

    public static boolean isTransient(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = error; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof RetriableException) {
                return true;
            }
            if (current instanceof HttpException http && (http.statusCode() == 429
                    || (http.statusCode() >= 500 && http.statusCode() <= 599))) {
                return true;
            }
            if (current instanceof java.util.concurrent.TimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof HttpTimeoutException
                    || current instanceof InterruptedIOException) {
                return true;
            }
            String name = current.getClass().getSimpleName();
            if (name.contains("Timeout") || name.contains("RateLimit")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && TRANSIENT_MESSAGE.matcher(message).matches()) {
                return true;
            }
        }
        return false;
    }

    public StreamingChatModel resolveStreamingModel() {
        return models.currentStreaming();
    }

    public void stream(StreamingChatModel model, String prompt, StreamCancellation cancellation,
                       StreamCallbacks callbacks) {
        stream(cancellation, callbacks, handler -> model.chat(prompt, handler));
    }

    public void stream(StreamingChatModel model, ChatRequest request, StreamCancellation cancellation,
                       StreamCallbacks callbacks) {
        stream(cancellation, callbacks, handler -> model.chat(request, handler));
    }

    private void stream(StreamCancellation cancellation, StreamCallbacks callbacks,
                        Consumer<StreamingChatResponseHandler> chat) {
        if (cancellation.isCancelled()) {
            return;
        }
        var handler = new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(PartialResponse partial, PartialResponseContext context) {
                if (cancellation.bind(context.streamingHandle())) {
                    onPartialResponse(partial.text());
                }
            }

            @Override
            public void onPartialResponse(String text) {
                if (text != null && !text.isEmpty() && !cancellation.isCancelled()) {
                    callbacks.onDelta(text);
                }
            }

            @Override
            public void onPartialThinking(PartialThinking partial, PartialThinkingContext context) {
                cancellation.bind(context.streamingHandle());
            }

            @Override
            public void onPartialToolCall(PartialToolCall partial, PartialToolCallContext context) {
                cancellation.bind(context.streamingHandle());
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                if (!cancellation.isCancelled()) {
                    callbacks.onComplete(response);
                }
            }

            @Override
            public void onError(Throwable error) {
                if (!cancellation.isCancelled()) {
                    callbacks.onError(error);
                }
            }
        };
        try {
            chat.accept(handler);
        } catch (RuntimeException exception) {
            handler.onError(exception);
        }
    }

    public JsonNode completeJson(String prompt) {
        String content = complete(prompt);
        try {
            return parseJson(content);
        } catch (JsonProcessingException e) {
            content = complete(prompt + "\n\n注意：上一次输出不是合法 JSON。请只输出一个合法 JSON 对象，不要任何解释文字。");
        }
        try {
            return parseJson(content);
        } catch (JsonProcessingException e) {
            String output = content == null ? "" : content;
            throw new IllegalStateException(
                    "LLM 未返回合法 JSON：" + output.substring(0, Math.min(300, output.length())), e);
        }
    }

    private JsonNode parseJson(String content) throws JsonProcessingException {
        String json = content == null ? "" : content.strip()
                .replaceFirst("(?s)^```(?:json)?\\s*(.*?)\\s*```$", "$1");
        JsonNode result = objectMapper.readTree(firstJsonValue(json));
        if (result == null || result.isMissingNode()) {
            throw new JsonParseException(null, "LLM 未返回合法 JSON");
        }
        return result;
    }

    private static String firstJsonValue(String text) {
        int first = 0;
        while (first < text.length() && text.charAt(first) != '{' && text.charAt(first) != '[') {
            first++;
        }

        int depth = 0;
        boolean inString = false;
        for (int i = first; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '"') {
                    inString = false;
                }
            } else if (ch == '"') {
                inString = true;
            } else if (ch == '{' || ch == '[') {
                depth++;
            } else if (ch == '}' || ch == ']') {
                if (--depth == 0) {
                    return text.substring(first, i + 1);
                }
            }
        }
        return text;
    }

    public interface StreamCallbacks {
        void onDelta(String text);

        void onComplete();

        default void onComplete(ChatResponse response) {
            onComplete();
        }

        void onError(Throwable error);
    }

    public static final class StreamCancellation {
        private volatile boolean cancelled;
        private StreamingHandle handle;

        public boolean isCancelled() {
            return cancelled;
        }

        public void cancel() {
            StreamingHandle activeHandle;
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                activeHandle = handle;
            }
            if (activeHandle != null) {
                activeHandle.cancel();
            }
        }

        private boolean bind(StreamingHandle receivedHandle) {
            synchronized (this) {
                if (!cancelled) {
                    handle = receivedHandle;
                    return true;
                }
                if (handle == receivedHandle) {
                    return false;
                }
                handle = receivedHandle;
            }
            receivedHandle.cancel();
            return false;
        }
    }
}
