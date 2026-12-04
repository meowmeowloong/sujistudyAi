package com.sujistudy.llm;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
import org.springframework.stereotype.Component;

@Component
public class LlmSupport {
    private final ChatModelFactory models;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LlmSupport(ChatModelFactory models) {
        this.models = models;
    }

    public String complete(String prompt) {
        ChatModel model = models.current();
        try {
            ChatResponse response = model.chat(UserMessage.from(prompt));
            return response.aiMessage().text();
        } catch (Exception e) {
            throw new IllegalStateException("LLM 调用失败", e);
        }
    }

    public StreamingChatModel resolveStreamingModel() {
        return models.currentStreaming();
    }

    public void stream(StreamingChatModel model, String prompt, StreamCancellation cancellation,
                       StreamCallbacks callbacks) {
        if (cancellation.isCancelled()) {
            return;
        }
        var handler = new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(PartialResponse partial, PartialResponseContext context) {
                if (!cancellation.bind(context.streamingHandle())) {
                    return;
                }
                String text = partial.text();
                if (text != null && !text.isEmpty() && !cancellation.isCancelled()) {
                    callbacks.onDelta(text);
                }
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                if (!cancellation.isCancelled()) {
                    callbacks.onComplete();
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
            model.chat(prompt, handler);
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
