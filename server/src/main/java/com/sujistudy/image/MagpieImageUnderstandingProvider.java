package com.sujistudy.image;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.ChatModelFactory.VisionModel;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Component
public class MagpieImageUnderstandingProvider implements ImageUnderstandingProvider {
    private static final String PROMPT = "你是备考资料图像理解助手。请阅读这张图片，只输出严格 JSON，不要 Markdown 代码块，不要多余文字。JSON 结构：{\"summary\":\"这张图讲什么，一到两句\",\"keyElements\":[\"图中关键标注，如设备/IP/链路/公式\"],\"relatedPoints\":[\"可能关联的考点\"]}。";

    private final ChatModel magpieChatModel;
    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String model;
    private final ChatModelFactory chatModelFactory;

    public MagpieImageUnderstandingProvider(ChatModel magpieChatModel, String model) {
        this(magpieChatModel, model, null);
    }

    @Autowired
    public MagpieImageUnderstandingProvider(@Qualifier("magpieChatModel") ChatModel magpieChatModel,
            @Value("${SUJISTUDY_MAGPIE_VISION_MODEL:}") String model,
            ChatModelFactory chatModelFactory) {
        this.magpieChatModel = magpieChatModel;
        this.model = model;
        this.chatModelFactory = chatModelFactory;
    }

    @Override
    public ImageDescription describe(byte[] imageBytes, String contentType) {
        return describe(imageBytes, contentType, null);
    }

    @Override
    public ImageDescription describe(byte[] imageBytes, String contentType, String prompt) {
        String effectivePrompt = prompt == null || prompt.isBlank() ? PROMPT : prompt;
        try {
            String base64 = Base64.getEncoder().encodeToString(imageBytes);
            ImageContent image = ImageContent.from(base64, contentType);
            UserMessage message = UserMessage.from(effectivePrompt, image);
            VisionModel vision = chatModelFactory == null
                    ? new VisionModel(magpieChatModel, model) : chatModelFactory.currentVision(magpieChatModel, model);
            ChatResponse response = vision.chatModel().chat(message);
            String content = response.aiMessage().text();
            return parseContent(content, vision.modelName());
        } catch (Exception e) {
            throw new IllegalStateException("调用 Magpie 图片理解失败");
        }
    }

    private ImageDescription parseContent(String content, String modelName) {
        String fallback = content == null ? "" : content.strip();
        String json = fallback.replaceFirst("(?s)^```(?:json)?\\s*(.*?)\\s*```$", "$1");
        try {
            JsonNode description = objectMapper.readTree(json);
            if (description != null && description.isObject()) {
                return new ImageDescription(description.path("summary").asText(),
                        readArray(description.path("keyElements")),
                        readArray(description.path("relatedPoints")), modelName);
            }
        } catch (JsonProcessingException ignored) {
            // Preserve the original content when the model returns plain text.
        }
        return new ImageDescription(fallback, List.of(), List.of(), modelName);
    }

    private static List<String> readArray(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(element -> values.add(element.asText()));
        }
        return values;
    }
}
