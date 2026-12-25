package com.sujistudy.assistant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AssistantStreamParserTest {
    private static final String CITATIONS = "[{\"pointId\":11,\"evidenceId\":21}]";

    @Test
    void returnsOrdinaryTextImmediately() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("第一步")).isEqualTo("第一步");
        assertThat(parser.accept(" sends SYN.\n")).isEqualTo(" sends SYN.\n");
    }

    @Test
    void recognizesASplitMarkerAndNeverEmitsCitationJson() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("**发送 SYN**\n<")).isEqualTo("**发送 SYN**\n");
        assertThat(parser.accept("<<CITA")).isEmpty();
        assertThat(parser.accept("TIONS>>")).isEmpty();
        assertThat(parser.accept(">\n[{")).isEmpty();
        assertThat(parser.accept(CITATIONS.substring(2))).isEmpty();
        assertThat(parser.finish()).isEqualTo(new AssistantStreamParser.ParsedResult(
                "**发送 SYN**", CITATIONS, true));
    }

    @Test
    void releasesLiteralAngleBracketsAsSoonAsTheyCannotBelongToTheMarker() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("若 x <")).isEqualTo("若 x ");
        assertThat(parser.accept(" y，比较 <<")).isEqualTo("< y，比较 ");
        assertThat(parser.accept("<x<")).isEqualTo("<<<x");
        assertThat(parser.accept("<<CITATIONS>>>" + CITATIONS)).isEmpty();
        assertThat(parser.finish()).isEqualTo(new AssistantStreamParser.ParsedResult(
                "若 x < y，比较 <<<x", CITATIONS, true));
    }

    @Test
    void stripsTheOptionalJsonFenceFromCitations() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("  正文\n<<<CITATIONS>>>\n```json\n")).isEqualTo("  正文\n");
        assertThat(parser.accept(CITATIONS + "\n```\n")).isEmpty();
        assertThat(parser.finish()).isEqualTo(new AssistantStreamParser.ParsedResult("正文", CITATIONS, true));
    }

    @Test
    void restoresAnUnfinishedMarkerCandidateToTheAnswer() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("  正文 <<<CIT")).isEqualTo("  正文 ");
        assertThat(parser.finish()).isEqualTo(new AssistantStreamParser.ParsedResult("正文 <<<CIT", "", false));
    }

    @Test
    void stripsDeepSeekDsmlToolMarkupAcrossSplitChunks() {
        var parser = new AssistantStreamParser();

        assertThat(parser.accept("好的，<｜")).isEqualTo("好的，");
        assertThat(parser.accept("｜DSML｜｜ calls>\n")).isEmpty();
        assertThat(parser.accept("<｜｜DSML｜｜ invoke name=\"search_material_evidence\">\n")).isEmpty();
        assertThat(parser.accept("<｜｜DSML｜｜ parameter name=\"limit\" string=\"false\">30</｜｜DSML｜｜ parameter>\n")).isEmpty();
        assertThat(parser.accept("</｜｜DSML｜｜ invoke>\n</｜｜DSML｜｜ calls>\n\n")).isEmpty();
        assertThat(parser.accept("整理结果如下。")).isEqualTo("整理结果如下。");
        assertThat(parser.finish()).isEqualTo(new AssistantStreamParser.ParsedResult("好的，整理结果如下。", "", false));
    }

    @Test
    void stripsHistoricalDsmlBlocksAndUnclosedTail() {
        String raw = """
                <｜｜DSML｜｜ calls>
                <｜｜DSML｜｜ invoke name="search_material_evidence">
                <｜｜DSML｜｜ parameter name="query" string="true">目录</｜｜DSML｜｜ parameter>
                </｜｜DSML｜｜ invoke>
                </｜｜DSML｜｜ calls>

                已完成检索。""";
        assertThat(AssistantStreamParser.stripToolMarkup(raw)).isEqualTo("已完成检索。");
        assertThat(AssistantStreamParser.stripToolMarkup("结果 <|DSML|calls><|DSML|invoke name=\"x\">"))
                .isEqualTo("结果");
        assertThat(AssistantStreamParser.stripToolMarkup("若 a < b 且 c < 3")).isEqualTo("若 a < b 且 c < 3");
    }
}
