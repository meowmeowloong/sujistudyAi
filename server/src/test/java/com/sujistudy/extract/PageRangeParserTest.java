package com.sujistudy.extract;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PageRangeParserTest {

    @Test
    void treatsEmptyAndAllAsEveryPage() {
        assertThat(PageRangeParser.normalizeAndValidateSyntax(null)).isNull();
        assertThat(PageRangeParser.normalizeAndValidateSyntax("   ")).isNull();
        assertThat(PageRangeParser.normalizeAndValidateSyntax(" all ")).isNull();
        assertThat(PageRangeParser.parse(null, 3, true)).containsExactly(1, 2, 3);
        assertThat(PageRangeParser.parse("ALL", 3, false)).containsExactly(1, 2, 3);
        assertThat(PageRangeParser.parse("", 0, true)).isEmpty();
    }

    @Test
    void normalizesMixedSeparatorsAndWhitespace() {
        assertThat(PageRangeParser.normalizeAndValidateSyntax(" 1 - 5 ， 8, 12 ")).isEqualTo("1-5,8,12");
        assertThat(PageRangeParser.normalizeAndValidateSyntax("8, 1-5, 12")).isEqualTo("1-5,8,12");
    }

    @Test
    void parsesDedupSortedPages() {
        assertThat(PageRangeParser.parse("1-5, 8, 12", 12, true))
                .containsExactly(1, 2, 3, 4, 5, 8, 12);
        assertThat(PageRangeParser.parse("3, 3, 1-2, 2", 5, true))
                .containsExactly(1, 2, 3);
        assertThat(PageRangeParser.parse("2-4", 5, true)).containsExactly(2, 3, 4);
    }

    @Test
    void rejectsMalformedSyntax() {
        for (String invalid : List.of("abc", "0", "-3", "5-2", "1,,3", "1-", "1 2", "1-5-7")) {
            assertThatThrownBy(() -> PageRangeParser.normalizeAndValidateSyntax(invalid))
                    .as("非法页码：%s", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("页码");
        }
    }

    @Test
    void rejectsOverlongSpec() {
        String overlong = "1,".repeat(101) + "1";

        assertThatThrownBy(() -> PageRangeParser.normalizeAndValidateSyntax(overlong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("200");
    }

    @Test
    void strictModeRejectsPagesOutsideDocument() {
        assertThatThrownBy(() -> PageRangeParser.parse("1-15", 10, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超出文档总页数").hasMessageContaining("10");
        assertThatThrownBy(() -> PageRangeParser.parse("12", 10, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超出文档总页数");
        assertThatThrownBy(() -> PageRangeParser.parse("1-5, 12", 10, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超出文档总页数");
    }

    @Test
    void nonStrictModeTruncatesRangesAndRejectsEmptyIntersection() {
        assertThat(PageRangeParser.parse("1-15", 10, false))
                .containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(PageRangeParser.parse("8-12, 1-2", 10, false))
                .containsExactly(1, 2, 8, 9, 10);
        assertThat(PageRangeParser.parse("12-15, 2", 10, false)).containsExactly(2);
        assertThatThrownBy(() -> PageRangeParser.parse("10", 5, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超出文档总页数");
    }
}
