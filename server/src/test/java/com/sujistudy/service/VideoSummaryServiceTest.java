package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.entity.VideoSummary;
import com.sujistudy.entity.VideoSummarySentence;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.mapper.VideoSummaryMapper;
import com.sujistudy.mapper.VideoSummarySentenceMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VideoSummaryServiceTest {

    private final List<VideoSegment> segments = List.of(
            segment(41L, 8000L, 10000L), segment(92L, 1000L, 3000L), segment(127L, 4000L, 5000L));

    @Test
    void resolvesOneBasedReferencesToPersistedIds() {
        var sentences = VideoSummaryService.parseSentences("""
                [{"text":"  第一条总结。  ","segments":[1,3]}]
                """, segments);

        assertThat(sentences).containsExactly(new VideoSummaryService.ParsedSentence(
                "第一条总结。", 4000L, 10000L, "41,127"));
    }

    @Test
    void takesTimeExtremesFromAllReferencesAndIgnoresModelTimes() {
        var sentences = VideoSummaryService.parseSentences("""
                [{"text":"引用分散在多个片段。","segments":[3,2,1],"startMs":0,"endMs":99999}]
                """, segments);

        assertThat(sentences).containsExactly(new VideoSummaryService.ParsedSentence(
                "引用分散在多个片段。", 1000L, 10000L, "127,92,41"));
    }

    @Test
    void acceptsArrayWrappedInExplanationAndCodeFence() {
        var sentences = VideoSummaryService.parseSentences("""
                以下是总结：
                ```json
                [{"text":"带前后缀的总结。","segments":[2]}]
                ```
                希望对你有帮助。
                """, segments);

        assertThat(sentences).containsExactly(new VideoSummaryService.ParsedSentence(
                "带前后缀的总结。", 1000L, 3000L, "92"));
    }

    @Test
    void keepsFirstOccurrenceOrderWhenReferencesRepeat() {
        var sentences = VideoSummaryService.parseSentences("""
                [{"text":"重复引用同一片段。","segments":[3,3,1,3,1]}]
                """, segments);

        assertThat(sentences).containsExactly(new VideoSummaryService.ParsedSentence(
                "重复引用同一片段。", 4000L, 10000L, "127,41"));
    }

    @Test
    void dropsEntireEntriesWithInvalidReferencesOrBlankText() {
        var sentences = VideoSummaryService.parseSentences("""
                [
                  {"text":"引用数据库 ID。","segments":[1,41]},
                  {"text":"引用越界。","segments":[4]},
                  {"text":"从零开始。","segments":[0]},
                  {"text":"引用不是整数。","segments":[1.5]},
                  {"text":"引用是字符串。","segments":["1"]},
                  {"text":"引用为空。","segments":[]},
                  {"text":"　 ","segments":[1]},
                  {"text":"有效句子。","segments":[2]}
                ]
                """, segments);

        assertThat(sentences).containsExactly(new VideoSummaryService.ParsedSentence(
                "有效句子。", 1000L, 3000L, "92"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{\"text\":\"没有合法引用。\",\"segments\":[-1,99]}]"})
    void rejectsResultsWithNoValidSentences(String json) {
        assertThatThrownBy(() -> VideoSummaryService.parseSentences(json, segments))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "["})
    void rejectsNonArrayOrMalformedJson(String json) {
        assertThatThrownBy(() -> VideoSummaryService.parseSentences(json, segments))
                .isInstanceOf(IllegalStateException.class);
    }

    @Nested
    class Generation {
        private static final long MATERIAL_ID = 5L;
        private static final long SUMMARY_ID = 8L;
        private static final long OWNER_ID = 12L;
        private static final String MODEL_RESPONSE = "[{\"text\":\"总结句子。\",\"segments\":[1]}]";

        private final MaterialMapper materialMapper = mock(MaterialMapper.class);
        private final VideoSegmentMapper segmentMapper = mock(VideoSegmentMapper.class);
        private final VideoSummaryMapper summaryMapper = mock(VideoSummaryMapper.class);
        private final VideoSummarySentenceMapper sentenceMapper = mock(VideoSummarySentenceMapper.class);
        private final LlmSupport llm = mock(LlmSupport.class);
        private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        private final VideoSummaryService service = new VideoSummaryService(materialMapper, segmentMapper,
                summaryMapper, sentenceMapper, llm, transactionManager);
        private final VideoSummary existing = new VideoSummary();

        @BeforeEach
        void setUp() {
            var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
            for (Class<?> entity : List.of(Material.class, VideoSummary.class, VideoSummarySentence.class)) {
                TableInfoHelper.initTableInfo(assistant, entity);
            }
            Material material = new Material();
            material.setMaterialType(MaterialType.VIDEO);
            material.setUserId(OWNER_ID);
            when(materialMapper.selectOne(any())).thenReturn(material);
            existing.setId(SUMMARY_ID);
            existing.setStatus("READY");
        }

        @Test
        void returnsMissingWithEmptySentencesWhenThereIsNoSummary() {
            assertThat(service.get(MATERIAL_ID)).isEqualTo(new VideoSummaryService.SummaryView("MISSING", null, List.of()));
            verifyNoInteractions(sentenceMapper);
        }

        @Test
        void skipsGenerationWhenAnotherRequestAlreadyStartedIt() {
            existing.setStatus("GENERATING");
            when(summaryMapper.selectOne(any())).thenReturn(existing);
            when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

            service.generate(MATERIAL_ID);

            assertThat(service.get(MATERIAL_ID).status()).isEqualTo("GENERATING");
            verifyNoInteractions(segmentMapper, sentenceMapper, llm);
        }

        @Test
        void takesOverGeneratingSummaryAfterTenMinutes() {
            existing.setStatus("GENERATING");
            existing.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
            when(transactionManager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
            when(summaryMapper.selectOne(any())).thenReturn(existing);
            when(summaryMapper.update(isNull(), any())).thenReturn(1);
            when(segmentMapper.selectList(any())).thenReturn(segments);
            when(llm.complete(any())).thenReturn(MODEL_RESPONSE);

            service.generate(MATERIAL_ID);

            verify(llm).complete(any());
            verify(sentenceMapper).insert(argThat((VideoSummarySentence sentence) ->
                    sentence.getSummaryId() == SUMMARY_ID && sentence.getSeq() == 1));
        }

        @Test
        void skipsTakeoverWhileGeneratingIsStillFresh() {
            existing.setStatus("GENERATING");
            existing.setUpdatedAt(LocalDateTime.now().minusMinutes(1));
            when(summaryMapper.selectOne(any())).thenReturn(existing);
            when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

            service.generate(MATERIAL_ID);

            verifyNoInteractions(segmentMapper, sentenceMapper, llm);
        }

        @Test
        void rollsBackIncompleteReplacementBeforeWritingFailureInANewTransaction() {
            var claim = new SimpleTransactionStatus();
            var replacement = new SimpleTransactionStatus();
            var failure = new SimpleTransactionStatus();
            when(transactionManager.getTransaction(any())).thenReturn(claim, replacement, failure);
            when(summaryMapper.selectOne(any())).thenReturn(existing);
            when(summaryMapper.update(isNull(), any())).thenReturn(1);
            VideoSegment transcript = segment(41L, 8000L, 10000L);
            transcript.setText("供总结引用的转写。");
            when(segmentMapper.selectList(any())).thenReturn(List.of(transcript));
            when(llm.complete(any())).thenAnswer(call -> {
                assertThat(UserContext.current()).isEqualTo(OWNER_ID);
                assertThat(call.<String>getArgument(0)).contains("[1] 8000-10000 供总结引用的转写。");
                return MODEL_RESPONSE;
            });
            when(sentenceMapper.insert(any(VideoSummarySentence.class)))
                    .thenThrow(new IllegalStateException("错".repeat(501)));

            service.generate(MATERIAL_ID);

            assertThat(UserContext.current()).isNull();
            var order = inOrder(transactionManager, llm, sentenceMapper, summaryMapper);
            order.verify(transactionManager).commit(claim);
            order.verify(llm).complete(any());
            order.verify(sentenceMapper).delete(any());
            order.verify(sentenceMapper).insert(argThat((VideoSummarySentence sentence) ->
                    sentence.getSummaryId() == SUMMARY_ID && sentence.getSeq() == 1
                            && sentence.getSegmentIds().equals("41")));
            order.verify(transactionManager).rollback(replacement);
            order.verify(summaryMapper).update(isNull(), argThat(wrapper -> {
                var update = (LambdaUpdateWrapper<VideoSummary>) wrapper;
                update.getSqlSet();
                return update.getParamNameValuePairs().values().containsAll(List.of("FAILED", "错".repeat(500)));
            }));
            order.verify(transactionManager).commit(failure);
        }

        @Test
        void skipsSentenceWritesIfReplacementUploadDeletedTheClaimedSummary() {
            when(transactionManager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
            when(summaryMapper.selectOne(any())).thenReturn(existing);
            when(summaryMapper.update(isNull(), any())).thenReturn(1, 0);
            when(segmentMapper.selectList(any())).thenReturn(segments);
            when(llm.complete(any())).thenReturn(MODEL_RESPONSE);

            service.generate(MATERIAL_ID);

            verifyNoInteractions(sentenceMapper);
        }
    }

    private static VideoSegment segment(long id, long startMs, long endMs) {
        var segment = new VideoSegment();
        segment.setId(id);
        segment.setStartMs(startMs);
        segment.setEndMs(endMs);
        return segment;
    }
}
