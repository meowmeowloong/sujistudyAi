package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoEmphasisItem;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoEmphasisItemMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VideoEmphasisServiceTest {

    private final List<VideoSegment> segments = List.of(
            segment(41L, 8000L, 10000L, "这个公式必考，经常扣分。"),
            segment(92L, 1000L, 3000L, "普通内容。"),
            segment(127L, 4000L, 5000L, "注意定义域。"));

    @Test
    void resolvesReferencesFromRealSegmentsAndRecordsQuoteAndKeywords() {
        var items = VideoEmphasisService.parseItems("""
                [{"category":"MUST_TEST","summary":"  公式必考  ","segments":[1,3],
                  "startMs":0,"endMs":99999}]
                """, segments);

        assertThat(items).containsExactly(new VideoEmphasisService.ParsedItem(
                "MUST_TEST", "公式必考", "这个公式必考，经常扣分。 注意定义域。",
                "必考,注意,经常扣分", 4000L, 10000L, "41,127"));
    }

    @Test
    void dropsInvalidCategoriesReferencesAndTimeRanges() {
        List<VideoSegment> invalidSegments = List.of(
                segment(41L, 8000L, 10000L, "有效必考"),
                segment(92L, -10L, 20L, "负时间"),
                segment(127L, 500L, 500L, "零时长"));
        var items = VideoEmphasisService.parseItems("""
                [
                  {"category":"MUST_TEST","summary":"有效条目","segments":[1]},
                  {"category":"OTHER","summary":"未知分类","segments":[1]},
                  {"category":"MUST_TEST","summary":"越界","segments":[4]},
                  {"category":"MUST_TEST","summary":"从零开始","segments":[0]},
                  {"category":"MUST_TEST","summary":"浮点序号","segments":[1.5]},
                  {"category":"MUST_TEST","summary":"字符串序号","segments":["1"]},
                  {"category":"MUST_TEST","summary":"  ","segments":[1]},
                  {"category":"MUST_TEST","summary":"空引用","segments":[]},
                  {"category":"MUST_TEST","summary":"负时间","segments":[2]},
                  {"category":"MUST_TEST","summary":"零时长","segments":[3]}
                ]
                """, invalidSegments);

        assertThat(items).hasSize(1);
        assertThat(items.get(0).summary()).isEqualTo("有效条目");
    }

    @Test
    void acceptsEmptyArrayAndArrayWrappedInCodeFenceAndText() {
        assertThat(VideoEmphasisService.parseItems("[]", segments)).isEmpty();

        var items = VideoEmphasisService.parseItems("""
                以下是重点：
                ```json
                [{"category":"TRAP","summary":"注意定义域","segments":[3]}]
                ```
                希望有帮助。
                """, segments);

        assertThat(items).containsExactly(new VideoEmphasisService.ParsedItem(
                "TRAP", "注意定义域", "注意定义域。", "注意", 4000L, 5000L, "127"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[", ""})
    void rejectsMalformedOrNonArrayJson(String json) {
        assertThatThrownBy(() -> VideoEmphasisService.parseItems(json, segments))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void matchesFourSignalCategoriesAndMergesOverlappingOrAdjacentWindows() {
        List<VideoSegment> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            many.add(segment(i + 1L, i * 1000L, i * 1000L + 1000L, "普通讲解"));
        }
        many.set(1, segment(2L, 1000L, 2000L, "这里必考"));
        many.set(4, segment(5L, 4000L, 5000L, "容易错，记下来"));
        many.set(9, segment(10L, 9000L, 10000L, "期末考试范围注意"));

        var matched = VideoEmphasisService.matchSegments(many);

        assertThat(matched).containsKeys(1, 4, 9);
        assertThat(matched.get(1)).containsExactly("必考");
        assertThat(matched.get(4)).containsExactlyInAnyOrder("容易错", "易错", "记下来");
        assertThat(matched.get(9)).containsExactlyInAnyOrder("注意", "考试范围", "期末");

        // 命中 1 扩为 [0,3]，命中 4 扩为 [2,6]，相邻合并为 [0,6]；命中 9 扩为 [7,11] 与前者相邻继续合并。
        assertThat(VideoEmphasisService.buildWindows(12, matched.keySet()))
                .containsExactly(new VideoEmphasisService.Window(0, 11));

        assertThat(VideoEmphasisService.buildWindows(12, Set.of(0, 9)))
                .containsExactly(new VideoEmphasisService.Window(0, 2), new VideoEmphasisService.Window(7, 11));
    }

    @Nested
    class Generation {
        private static final long MATERIAL_ID = 5L;
        private static final long EMPHASIS_ID = 88L;
        private static final long OWNER_ID = 12L;

        private final MaterialMapper materialMapper = mock(MaterialMapper.class);
        private final VideoSegmentMapper segmentMapper = mock(VideoSegmentMapper.class);
        private final VideoFrameMapper frameMapper = mock(VideoFrameMapper.class);
        private final VideoEmphasisMapper emphasisMapper = mock(VideoEmphasisMapper.class);
        private final VideoEmphasisItemMapper itemMapper = mock(VideoEmphasisItemMapper.class);
        private final LlmSupport llm = mock(LlmSupport.class);
        private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        private final VideoEmphasisService service = new VideoEmphasisService(materialMapper, segmentMapper,
                frameMapper, emphasisMapper, itemMapper, llm, transactionManager);

        @BeforeEach
        void setUp() {
            UserContext.clear();
            var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
            for (Class<?> entity : List.of(Material.class, VideoEmphasis.class, VideoEmphasisItem.class)) {
                TableInfoHelper.initTableInfo(assistant, entity);
            }
            Material material = new Material();
            material.setMaterialType(MaterialType.VIDEO);
            material.setUserId(OWNER_ID);
            when(materialMapper.selectOne(any())).thenReturn(material);
            when(transactionManager.getTransaction(any()))
                    .thenAnswer(call -> new SimpleTransactionStatus());
            doAnswer(invocation -> {
                VideoEmphasis emphasis = invocation.getArgument(0);
                emphasis.setId(EMPHASIS_ID);
                return 1;
            }).when(emphasisMapper).insert(any(VideoEmphasis.class));
            when(emphasisMapper.update(isNull(), any())).thenReturn(1);
            when(frameMapper.selectList(any())).thenReturn(List.of());
        }

        @Test
        void persistsParsedEmphasisWithRealTimesKeywordsAndUserContext() {
            when(segmentMapper.selectList(any())).thenReturn(List.of(
                    segment(41L, 8000L, 10000L, "这个公式必考"),
                    segment(92L, 1000L, 3000L, "注意定义域"),
                    segment(127L, 4000L, 5000L, "其他内容")));
            when(llm.complete(any())).thenAnswer(call -> {
                assertThat(UserContext.current()).isEqualTo(OWNER_ID);
                String prompt = call.getArgument(0);
                assertThat(prompt).contains("[1] 8000-10000 这个公式必考");
                assertThat(prompt).contains("MUST_TEST");
                return """
                        [{"category":"MUST_TEST","summary":" 公式必考 ","segments":[1,2],
                          "startMs":0,"endMs":99999}]
                        """;
            });

            service.generate(MATERIAL_ID);

            assertThat(UserContext.current()).isNull();
            verify(emphasisMapper).insert(org.mockito.ArgumentMatchers.argThat((VideoEmphasis emphasis) ->
                    emphasis.getMaterialId() == MATERIAL_ID && "GENERATING".equals(emphasis.getStatus())));
            List<VideoEmphasisItem> items = captureInsertedItems();
            assertThat(items).hasSize(1);
            VideoEmphasisItem item = items.get(0);
            assertThat(item.getEmphasisId()).isEqualTo(EMPHASIS_ID);
            assertThat(item.getSeq()).isEqualTo(1);
            assertThat(item.getCategory()).isEqualTo("MUST_TEST");
            assertThat(item.getSummary()).isEqualTo("公式必考");
            assertThat(item.getStartMs()).isEqualTo(1000L);
            assertThat(item.getEndMs()).isEqualTo(10000L);
            assertThat(item.getSegmentIds()).isEqualTo("41,92");
            assertThat(item.getQuoteText()).isEqualTo("这个公式必考 注意定义域");
            assertThat(item.getMatchedKeywords()).isEqualTo("必考,注意");
            verify(itemMapper).delete(any());
        }

        @Test
        void zeroMatchesPersistsEmptyReadyWithoutCallingModelOrReadingFrames() {
            when(segmentMapper.selectList(any())).thenReturn(List.of(
                    segment(1L, 0L, 1000L, "大家今天上课"),
                    segment(2L, 1000L, 2000L, "继续讲下一章")));

            service.generate(MATERIAL_ID);

            verifyNoInteractions(llm, frameMapper);
            verify(itemMapper).delete(any());
            verify(itemMapper, never()).insert(any(VideoEmphasisItem.class));
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Wrapper<VideoEmphasis>> captor = ArgumentCaptor.forClass(Wrapper.class);
            verify(emphasisMapper).update(isNull(), captor.capture());
            var update = (LambdaUpdateWrapper<VideoEmphasis>) captor.getValue();
            assertThat(update.getSqlSet()).contains("status");
            assertThat(update.getParamNameValuePairs().values()).contains("READY");
        }

        @Test
        void scansTailSegmentsBeyondEightyWithoutTruncating() {
            List<VideoSegment> longVideo = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                longVideo.add(segment(i + 1L, i * 1000L, i * 1000L + 1000L, "普通讲解第" + i + "句"));
            }
            longVideo.set(99, segment(100L, 99000L, 100000L, "最后压轴必考"));
            when(segmentMapper.selectList(any())).thenReturn(longVideo);
            when(llm.complete(any())).thenAnswer(call -> {
                assertThat(call.<String>getArgument(0)).contains("[100] 99000-100000 最后压轴必考");
                return """
                        [{"category":"MUST_TEST","summary":"压轴考点必考","segments":[100]}]
                        """;
            });

            service.generate(MATERIAL_ID);

            List<VideoEmphasisItem> items = captureInsertedItems();
            assertThat(items).hasSize(1);
            assertThat(items.get(0).getStartMs()).isEqualTo(99000L);
            assertThat(items.get(0).getEndMs()).isEqualTo(100000L);
            assertThat(items.get(0).getSegmentIds()).isEqualTo("100");
        }

        @Test
        void appendsAtMostTwoNearbyFrameTextsWithinFiveSecondsAndTruncatesEach() {
            List<VideoSegment> many = new ArrayList<>();
            for (int i = 0; i < 9; i++) {
                many.add(segment(i + 1L, i * 1000L, i * 1000L + 1000L, "普通讲解" + i));
            }
            many.set(4, segment(5L, 4000L, 5000L, "这一页注意标出来"));
            when(segmentMapper.selectList(any())).thenReturn(many);
            when(frameMapper.selectList(any())).thenReturn(List.of(
                    frame(1L, -3000L, "最早画面"),
                    frame(2L, 0L, "零零零" + "甲".repeat(400)),
                    frame(3L, 5000L, "画面二"),
                    frame(4L, 12000L, "画面三"),
                    frame(5L, 12001L, "超出范围")));
            when(llm.complete(any())).thenReturn("[]");

            service.generate(MATERIAL_ID);

            ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
            verify(llm).complete(prompt.capture());
            assertThat(prompt.getValue())
                    .contains("最早画面")
                    .contains("零零零" + "甲".repeat(297))
                    .doesNotContain("甲".repeat(298))
                    .doesNotContain("画面二")
                    .doesNotContain("画面三")
                    .doesNotContain("超出范围");
            verify(itemMapper).delete(any());
            verify(itemMapper, never()).insert(any(VideoEmphasisItem.class));
        }

        @Test
        void batchesLargeEmphasisWindowsAcrossModelCalls() {
            List<VideoSegment> large = new ArrayList<>();
            String filler = "课堂内容".repeat(250);
            for (int i = 0; i < 30; i++) {
                String text = filler;
                if (i == 2) {
                    text = "必考 " + filler;
                } else if (i == 15) {
                    text = "注意 " + filler;
                } else if (i == 28) {
                    text = "作业 " + filler;
                }
                large.add(segment(i + 1L, i * 1000L, i * 1000L + 1000L, text));
            }
            when(segmentMapper.selectList(any())).thenReturn(large);
            when(llm.complete(any())).thenReturn("[]");

            service.generate(MATERIAL_ID);

            ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
            verify(llm, times(2)).complete(prompts.capture());
            assertThat(prompts.getAllValues().get(0)).contains("必考").contains("注意");
            assertThat(prompts.getAllValues().get(1)).contains("作业");
            verify(itemMapper).delete(any());
            verify(itemMapper, never()).insert(any(VideoEmphasisItem.class));
        }

        @Test
        void skipsGenerationWhenAnotherRequestAlreadyStartedIt() {
            VideoEmphasis existing = emphasis("GENERATING");
            existing.setUpdatedAt(LocalDateTime.now().minusMinutes(1));
            when(emphasisMapper.selectOne(any())).thenReturn(existing);

            service.generate(MATERIAL_ID);

            verifyNoInteractions(segmentMapper, frameMapper, itemMapper, llm);
            verify(emphasisMapper, never()).insert(any(VideoEmphasis.class));
        }

        @Test
        void takesOverGeneratingEmphasisAfterTenMinutes() {
            VideoEmphasis existing = emphasis("GENERATING");
            existing.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
            when(emphasisMapper.selectOne(any())).thenReturn(existing);
            when(segmentMapper.selectList(any()))
                    .thenReturn(List.of(segment(41L, 8000L, 10000L, "这个必考")));
            when(llm.complete(any()))
                    .thenReturn("[{\"category\":\"MUST_TEST\",\"summary\":\"重点\",\"segments\":[1]}]");

            service.generate(MATERIAL_ID);

            verify(llm).complete(any());
            assertThat(captureInsertedItems()).hasSize(1);
        }

        @Test
        void skipsTakeoverWhileGeneratingIsStillFresh() {
            VideoEmphasis existing = emphasis("GENERATING");
            existing.setUpdatedAt(LocalDateTime.now().minusMinutes(1));
            when(emphasisMapper.selectOne(any())).thenReturn(existing);

            service.generate(MATERIAL_ID);

            verifyNoInteractions(segmentMapper, frameMapper, itemMapper, llm);
        }

        @Test
        void marksFailedWithTruncatedErrorWhenModelFails() {
            when(emphasisMapper.selectOne(any())).thenReturn(emphasis("READY"));
            when(segmentMapper.selectList(any()))
                    .thenReturn(List.of(segment(41L, 8000L, 10000L, "这个必考")));
            when(llm.complete(any())).thenThrow(new IllegalStateException("错".repeat(501)));

            service.generate(MATERIAL_ID);

            assertThat(UserContext.current()).isNull();
            verify(itemMapper, never()).insert(any(VideoEmphasisItem.class));
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Wrapper<VideoEmphasis>> captor = ArgumentCaptor.forClass(Wrapper.class);
            verify(emphasisMapper, times(2)).update(isNull(), captor.capture());
            var failureUpdate = (LambdaUpdateWrapper<VideoEmphasis>) captor.getAllValues().get(1);
            failureUpdate.getSqlSet();
            assertThat(failureUpdate.getParamNameValuePairs().values())
                    .contains("FAILED", "错".repeat(500));
            assertThat(failureUpdate.getParamNameValuePairs().values())
                    .doesNotContain("错".repeat(501));
        }

        @Test
        void skipsItemWritesIfReplacementUploadDeletedClaimedEmphasis() {
            when(segmentMapper.selectList(any()))
                    .thenReturn(List.of(segment(41L, 8000L, 10000L, "这个必考")));
            when(llm.complete(any()))
                    .thenReturn("[{\"category\":\"MUST_TEST\",\"summary\":\"重点\",\"segments\":[1]}]");
            when(emphasisMapper.update(isNull(), any())).thenReturn(0);

            service.generate(MATERIAL_ID);

            verifyNoInteractions(itemMapper);
        }

        @Test
        void skipsNonVideoMaterials() {
            Material quiz = new Material();
            quiz.setMaterialType(MaterialType.QUIZ);
            when(materialMapper.selectOne(any())).thenReturn(quiz);

            service.generate(MATERIAL_ID);

            verifyNoInteractions(segmentMapper, frameMapper, emphasisMapper, itemMapper, llm);
        }

        private VideoEmphasis emphasis(String status) {
            VideoEmphasis emphasis = new VideoEmphasis();
            emphasis.setId(EMPHASIS_ID);
            emphasis.setMaterialId(MATERIAL_ID);
            emphasis.setStatus(status);
            return emphasis;
        }

        private List<VideoEmphasisItem> captureInsertedItems() {
            ArgumentCaptor<VideoEmphasisItem> captor = ArgumentCaptor.forClass(VideoEmphasisItem.class);
            verify(itemMapper, org.mockito.Mockito.atLeastOnce()).insert(captor.capture());
            return captor.getAllValues();
        }
    }

    private static VideoSegment segment(long id, long startMs, long endMs, String text) {
        var segment = new VideoSegment();
        segment.setId(id);
        segment.setStartMs(startMs);
        segment.setEndMs(endMs);
        segment.setText(text);
        return segment;
    }

    private static VideoFrame frame(long id, long tsMs, String text) {
        var frame = new VideoFrame();
        frame.setId(id);
        frame.setTsMs(tsMs);
        frame.setText(text);
        return frame;
    }
}
