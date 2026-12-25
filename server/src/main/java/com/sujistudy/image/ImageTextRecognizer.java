package com.sujistudy.image;

import com.sujistudy.frame.FrameOcr;
import com.sujistudy.llm.ChatModelFactory;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class ImageTextRecognizer {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImageTextRecognizer.class);
    private static final String PROMPT = "你是试卷题干转写助手。请逐行转写图片中的题干、选项与答案，保持原有题号、标点与换行。"
            + "只输出图片中的文字，不要解释，不要总结，不要 Markdown 代码块。"
            + "如果图片中没有可读的题干文字，只输出：无法识别";
    private static final int MIN_TEXT_LENGTH = 4;
    private static final String UNRECOGNIZED = "无法识别";
    private static final Pattern QUESTION_START = Pattern.compile("^\\d{1,3}\\s*[.、．](?!\\d)");
    private static final Pattern OPTION_START = Pattern.compile("^[A-Da-d]\\s*[.、．)]");
    private static final Pattern ANSWER_START = Pattern.compile("^答案\\s*[：:]");

    private final FrameOcr ocr;
    private final ChatModel magpieChatModel;
    private final String model;
    private final ChatModelFactory chatModelFactory;

    public ImageTextRecognizer(FrameOcr ocr, ChatModel magpieChatModel, String model) {
        this(ocr, magpieChatModel, model, null);
    }

    @Autowired
    public ImageTextRecognizer(FrameOcr ocr,
                               @Qualifier("magpieChatModel") ChatModel magpieChatModel,
                               @Value("${SUJISTUDY_MAGPIE_VISION_MODEL:}") String model,
                               ChatModelFactory chatModelFactory) {
        this.ocr = ocr;
        this.magpieChatModel = magpieChatModel;
        this.model = model;
        this.chatModelFactory = chatModelFactory;
    }

    public Optional<String> recognize(byte[] imageBytes, String contentType) {
        return recognize(imageBytes, contentType, null);
    }

    public Optional<String> recognize(byte[] imageBytes, String contentType, String prompt) {
        String effectivePrompt = prompt == null || prompt.isBlank() ? PROMPT : prompt;
        Optional<String> localText = recognizeLocally(imageBytes, contentType, prompt);
        if (localText.isPresent()) {
            return localText;
        }
        return recognizeByVision(imageBytes, contentType, effectivePrompt);
    }

    private Optional<String> recognizeLocally(byte[] imageBytes, String contentType, String prompt) {
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("sujistudy-image-", suffixOf(contentType));
            Files.write(tempFile, imageBytes);
            String recognized = prompt == null || prompt.isBlank()
                    ? ocr.recognize(tempFile) : ocr.recognize(tempFile, prompt);
            String text = mergeWrappedLines(recognized == null ? "" : recognized.strip());
            if (isUsable(text)) {
                return Optional.of(text);
            }
            LOGGER.warn("本地 OCR 结果不可用，回退视觉模型");
        } catch (Exception exception) {
            LOGGER.warn("本地 OCR 识别图片题干失败，回退视觉模型");
        } finally {
            deleteQuietly(tempFile);
        }
        return Optional.empty();
    }

    private Optional<String> recognizeByVision(byte[] imageBytes, String contentType, String prompt) {
        String base64 = Base64.getEncoder().encodeToString(imageBytes);
        UserMessage message = UserMessage.from(prompt, ImageContent.from(base64, contentType));
        ChatResponse response;
        try {
            ChatModel vision = chatModelFactory == null
                    ? magpieChatModel : chatModelFactory.currentVision(magpieChatModel, model).chatModel();
            response = vision.chat(message);
        } catch (Exception exception) {
            throw new IllegalStateException("调用 Magpie 图片题干转写失败");
        }
        String text = stripFence(response.aiMessage().text()).strip();
        if (!isUsable(text)) {
            return Optional.empty();
        }
        return Optional.of(text);
    }

    private static String mergeWrappedLines(String text) {
        List<String> merged = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (merged.isEmpty() || isStructuralLine(line)) {
                merged.add(line);
                continue;
            }
            int lastIndex = merged.size() - 1;
            merged.set(lastIndex, joinWrapped(merged.get(lastIndex), line));
        }
        return String.join("\n", merged);
    }

    private static boolean isStructuralLine(String line) {
        return QUESTION_START.matcher(line).find()
                || OPTION_START.matcher(line).find()
                || ANSWER_START.matcher(line).find();
    }

    private static String joinWrapped(String previous, String current) {
        if (isAsciiAlphanumeric(previous.charAt(previous.length() - 1))
                && isAsciiAlphanumeric(current.charAt(0))) {
            return previous + " " + current;
        }
        return previous + current;
    }

    private static boolean isAsciiAlphanumeric(char value) {
        return (value >= '0' && value <= '9') || (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z');
    }

    private static boolean isUsable(String text) {
        return text.length() >= MIN_TEXT_LENGTH && !text.contains(UNRECOGNIZED);
    }

    private static String suffixOf(String contentType) {
        String normalized = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "image/gif" -> ".gif";
            case "image/bmp" -> ".bmp";
            default -> ".png";
        };
    }

    private static void deleteQuietly(Path tempFile) {
        if (tempFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException ignored) {
        }
    }

    private static String stripFence(String content) {
        if (content == null) {
            return "";
        }
        return content.replaceFirst("(?s)^```(?:[A-Za-z]+)?\\s*(.*?)\\s*```$", "$1");
    }
}
