package com.sujistudy.ilearn;

import com.sujistudy.asr.AsrSegment;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WebVttParserTest {

    @Test
    void parsesStandardVttSkipsMetadataStripsInlineTagsAndSortsByStart() {
        String vtt = """
                \uFEFFWEBVTT - 课程字幕
                Kind: captions
                Language: zh-CN

                STYLE
                ::cue { color: white; }

                NOTE
                这是注释块
                00:00:01.000 --> 00:00:02.000
                不应当被解析

                2
                00:01:05.500 --> 00:01:10.250 align:start position:0%
                <v 张老师>今天讲 <b>拉格朗日中值定理</b></v>
                注意 &lt;a, b&gt; &amp; 闭区间

                1
                00:02,100 --> 00:05,45
                <c.highlight>大家好</c>，开始上课

                invalid-range
                00:10.000 --> 00:08.000
                结束时间早于开始时间

                invalid-timestamp
                00:99.000 --> 01:01.000
                非法秒数

                empty-after-strip
                00:12.000 --> 00:14.000
                <i>   </i>
                """;

        List<AsrSegment> segments = WebVttParser.parse(vtt);

        assertThat(segments).containsExactly(
                new AsrSegment(2_100L, 5_450L, "大家好，开始上课", null),
                new AsrSegment(65_500L, 70_250L, "今天讲 拉格朗日中值定理 注意 <a, b> & 闭区间", null)
        );
    }

    @Test
    void returnsEmptyListForNullBlankOrHeaderOnlyInput() {
        assertThat(WebVttParser.parse(null)).isEmpty();
        assertThat(WebVttParser.parse("   \n\r\n  ")).isEmpty();
        assertThat(WebVttParser.parse("WEBVTT\n\nNOTE only comment")).isEmpty();
    }

    @Test
    void handlesHoursOverTwoDigitsAndSingleDigitFractionalMillis() {
        String vtt = """
                WEBVTT

                01:02:03.5 --> 10:00:00.009
                长录播测试
                """;

        List<AsrSegment> segments = WebVttParser.parse(vtt);

        assertThat(segments).containsExactly(
                new AsrSegment(3_723_500L, 36_000_009L, "长录播测试", null)
        );
    }

    @Test
    void ignoresOverflowingHoursAndAvoidsDoubleUnescapingAmpEntities() {
        assertThat(WebVttParser.parseTimestampMs("999999999999999999999:00:00.000")).isEqualTo(-1L);
        assertThat(WebVttParser.parseTimestampMs("999999999999999:00:00.000")).isEqualTo(-1L);

        String vtt = """
                WEBVTT

                999999999999999999999:00:00.000 --> 999999999999999999999:00:05.000
                超长小时数应被忽略

                00:00:01.000 --> 00:00:03.000
                字面实体 &amp;lt;tag&amp;gt; 与 &amp;amp; 保持单次解码
                """;

        List<AsrSegment> segments = WebVttParser.parse(vtt);

        assertThat(segments).containsExactly(
                new AsrSegment(1_000L, 3_000L, "字面实体 &lt;tag&gt; 与 &amp; 保持单次解码", null)
        );
    }
}
