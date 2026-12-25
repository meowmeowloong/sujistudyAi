package com.sujistudy.image;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MagpieImageUnderstandingProviderTest {

    @Test
    void sendsCustomPromptAndParsesJsonDescription() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(UserMessage.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("{\"summary\":\"图主题\",\"keyElements\":[\"关键点\"],\"relatedPoints\":[\"考点\"]}"))
                .build());
        var provider = new MagpieImageUnderstandingProvider(chatModel, "test-vision");

        ImageDescription description = provider.describe(new byte[]{1, 2, 3}, "image/png", "自定义图像提示词");

        assertThat(description.summary()).isEqualTo("图主题");
        assertThat(description.keyElements()).containsExactly("关键点");
        assertThat(description.relatedPoints()).containsExactly("考点");
        ArgumentCaptor<UserMessage> captor = ArgumentCaptor.forClass(UserMessage.class);
        verify(chatModel).chat(captor.capture());
        assertThat(captor.getValue().toString()).contains("自定义图像提示词");
    }

    @Test
    void fallsBackToDefaultPromptWhenPromptIsBlank() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(UserMessage.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("{\"summary\":\"默认\"}"))
                .build());
        var provider = new MagpieImageUnderstandingProvider(chatModel, "test-vision");

        provider.describe(new byte[]{1, 2, 3}, "image/png", " ");

        ArgumentCaptor<UserMessage> captor = ArgumentCaptor.forClass(UserMessage.class);
        verify(chatModel).chat(captor.capture());
        assertThat(captor.getValue().toString()).contains("JSON").contains("summary");
    }
}
