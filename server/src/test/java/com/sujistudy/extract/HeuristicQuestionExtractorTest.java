package com.sujistudy.extract;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class HeuristicQuestionExtractorTest {

    @Test
    void extractsQuizAndPastExamQuestions() throws IOException {
        HeuristicQuestionExtractor extractor = new HeuristicQuestionExtractor();
        List<ExtractedQuestion> quiz = extractor.extract(readSample("/samples/quiz-sample.md"));
        assertThat(quiz).hasSize(53);
        assertThat(quiz).filteredOn(question -> "1".equals(question.questionNo()))
                .singleElement().satisfies(question -> {
                    assertThat(question.options()).hasSize(4);
                    assertThat(question.answer()).isEqualTo("C");
                });
        assertThat(quiz).filteredOn(question -> "8".equals(question.questionNo()))
                .singleElement().satisfies(question -> assertThat(question.answer()).isEqualTo("C"));

        List<ExtractedQuestion> pastExam = extractor.extract(readSample("/samples/past-exam-sample.md"));
        assertThat(pastExam).hasSizeGreaterThanOrEqualTo(18);
        assertThat(pastExam.stream().filter(question -> !question.imageRefs().isEmpty()).count())
                .isGreaterThanOrEqualTo(3);
        assertThat(pastExam).anySatisfy(question -> assertThat(question.questionNo()).isEqualTo("（1）"));
    }

    @Test
    void rejectsShortStemsAndKeepsSixCharacterStems() {
        HeuristicQuestionExtractor extractor = new HeuristicQuestionExtractor();

        assertThat(extractor.extract("> **① 协议**")).isEmpty();
        assertThat(extractor.extract("> **（1） 服务**")).isEmpty();
        assertThat(extractor.extract("1. 协议、服务")).isEmpty();
        assertThat(extractor.extract("""
                > **① 协议**
                > **② 网络协议分层**
                > **（1） 服务**
                > **（2） 域名解析过程**
                1. 协议、服务
                2. 数据传输方式
                """))
                .extracting(ExtractedQuestion::stem)
                .containsExactly("网络协议分层", "域名解析过程", "数据传输方式");
    }

    private String readSample(String resource) throws IOException {
        try (InputStream stream = getClass().getResourceAsStream(resource)) {
            assertThat(stream).as("resource %s", resource).isNotNull();
            return new String(stream.readAllBytes(), UTF_8);
        }
    }
}
