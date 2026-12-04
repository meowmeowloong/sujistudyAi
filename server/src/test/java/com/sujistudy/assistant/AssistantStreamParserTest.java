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
}
