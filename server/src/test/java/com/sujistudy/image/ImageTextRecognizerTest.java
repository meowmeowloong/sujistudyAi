package com.sujistudy.image;

import com.sujistudy.frame.FrameOcr;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ImageTextRecognizerTest {

    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");
    private static final String OCR_TEXT = "2. 如图所示，主机 A 的地址为 10.0.0.1，则主机 A 广播时会使用哪个地址？"
            + " A.主机A的MAC 地址 B.主机B的 MAC 地址 C. 默认网关的 MAC 地址 D. 广播 MAC 地址";

    private final FrameOcr ocr = mock(FrameOcr.class);
    private final ChatModel chatModel = mock(ChatModel.class);
    private final ImageTextRecognizer recognizer = new ImageTextRecognizer(ocr, chatModel, "auto/glm-5.3");

    @Test
    void returnsLocalOcrTextWithoutCallingVisionModel() {
        when(ocr.recognize(any())).thenReturn(OCR_TEXT);

        Optional<String> text = recognizer.recognize(PNG_BYTES, "image/png");

        assertThat(text).contains(OCR_TEXT);
        verifyNoInteractions(chatModel);
    }

    @Test
    void mergesWrappedOcrLinesButKeepsQuestionAndOptionsApart() {
        when(ocr.recognize(any())).thenReturn("""
                2. 如图所示，主机 A 的地址为 10.0.0.1，
                默认网关为 10.0.0.254，主机 B 的地址为
                10.0.0.2。主机 A 向主机 B 发送数据包时，
                该数据包的目的 MAC 地址是 ( )。

                A.主机A的MAC 地址

                B. 主机B的 MAC 地址

                C. 默认网关的 MAC 地址

                D. 广播 MAC 地址""");

        Optional<String> text = recognizer.recognize(PNG_BYTES, "image/png");

        assertThat(text).isPresent();
        assertThat(text.get()).contains("2. 如图所示");
        assertThat(text.get()).contains("10.0.0.2。主机 A 向主机 B 发送数据包时");
        assertThat(text.get().split("\n")).anySatisfy(line -> assertThat(line).startsWith("A."));
        assertThat(text.get().split("\n")).anySatisfy(line -> assertThat(line).startsWith("B."));
        assertThat(text.get().split("\n")).anySatisfy(line -> assertThat(line).startsWith("C."));
        assertThat(text.get().split("\n")).anySatisfy(line -> assertThat(line).startsWith("D."));
        verifyNoInteractions(chatModel);
    }

    @Test
    void fallsBackToVisionModelWhenOcrReturnsBlank() {
        when(ocr.recognize(any())).thenReturn("   ");
        when(chatModel.chat(any(UserMessage.class))).thenReturn(responseWith("1. 以下哪个协议属于传输层？"));

        Optional<String> text = recognizer.recognize(PNG_BYTES, "image/png");

        assertThat(text).contains("1. 以下哪个协议属于传输层？");
    }

    @Test
    void fallsBackToVisionModelWhenOcrThrows() {
        when(ocr.recognize(any())).thenThrow(new IllegalStateException("tesseract 不可用"));
        when(chatModel.chat(any(UserMessage.class))).thenReturn(responseWith("1. 以下哪个协议属于传输层？"));

        Optional<String> text = recognizer.recognize(PNG_BYTES, "image/png");

        assertThat(text).contains("1. 以下哪个协议属于传输层？");
    }

    @Test
    void fallsBackToVisionModelWhenOcrIsUnrecognizedOrTooShort() {
        when(ocr.recognize(any()))
                .thenReturn("无法识别")
                .thenReturn("ab");
        when(chatModel.chat(any(UserMessage.class))).thenReturn(responseWith("1. 以下哪个协议属于传输层？"));

        assertThat(recognizer.recognize(PNG_BYTES, "image/png")).contains("1. 以下哪个协议属于传输层？");
        assertThat(recognizer.recognize(PNG_BYTES, "image/png")).contains("1. 以下哪个协议属于传输层？");
    }

    @Test
    void returnsEmptyWhenBothOcrAndVisionAreUnusable() {
        when(ocr.recognize(any())).thenReturn("");
        when(chatModel.chat(any(UserMessage.class))).thenReturn(responseWith(""));

        assertThat(recognizer.recognize(PNG_BYTES, "image/png")).isEmpty();
    }

    @Test
    void throwsIllegalStateWhenVisionCallFails() {
        when(ocr.recognize(any())).thenReturn("");
        when(chatModel.chat(any(UserMessage.class))).thenThrow(new RuntimeException("vision down"));

        assertThatThrownBy(() -> recognizer.recognize(PNG_BYTES, "image/png"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("调用 Magpie 图片题干转写失败");
    }

    private static ChatResponse responseWith(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
}
