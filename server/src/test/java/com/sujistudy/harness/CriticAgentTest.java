package com.sujistudy.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CriticAgentTest {

    private static final List<Map<String, String>> EVIDENCE = List.of(Map.of("snippet", "Supporting text"));

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t"})
    void rejectsEvidenceBackedClaimWithMissingConclusion(String conclusion) {
        assertBatchStatus("INVALID", false, List.of(new NoteClaim("Section", "Point", conclusion, EVIDENCE)));
    }

    @Test
    void acceptsBatchWithSupportedAndUnsupportedClaims() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "Unsupported point", "Conclusion", List.of()),
                new NoteClaim("Section", "Supported point", "Conclusion", EVIDENCE)));
    }

    @Test
    void acceptsBatchWithoutEvidence() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "First point", "Conclusion", List.of()),
                new NoteClaim("Section", "Second point", "Another conclusion", null)));
    }

    @Test
    void forceFailsFirstBatchOnFirstPass() {
        assertBatchStatus("INVALID", true, List.of(new NoteClaim("Section", "Point", "Conclusion", EVIDENCE)));
    }

    @Test
    void rejectsConclusionThatTalksAboutEvidence() {
        assertBatchStatus("INVALID", false, List.of(
                new NoteClaim("Section", "MAC 地址长度", "证据仅提到 MAC 地址，未给出长度。", EVIDENCE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"待确认", "待确认。", "（部分待确认)"})
    void downgradesPlaceholderConclusion(String conclusion) {
        assertBatchStatus("PENDING_CONFIRM", false, List.of(
                new NoteClaim("Section", "Point", conclusion, EVIDENCE)));
    }

    @Test
    void invalidOutranksPlaceholderWithinOneBatch() {
        assertBatchStatus("INVALID", false, List.of(
                new NoteClaim("Section", "First point", "证据仅提到 MAC 地址，未给出长度。", EVIDENCE),
                new NoteClaim("Section", "Second point", "待确认", EVIDENCE)));
    }

    @Test
    void acceptsSubstantiveConclusionWithEvidence() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "三次握手", "TCP 三次握手建立连接，SYN、SYN-ACK、ACK 三步完成序号同步。", EVIDENCE)));
    }

    @Test
    void acceptsSubstantiveConclusionWithoutEvidence() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "三次握手", "TCP 三次握手建立连接，SYN、SYN-ACK、ACK 三步完成序号同步。", List.of())));
    }

    @Test
    void ignoresMetaConclusionWithoutEvidence() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "MAC 地址长度", "证据仅提到 MAC 地址，未给出长度。", List.of())));
    }

    @Test
    void ignoresPlaceholderConclusionWithoutEvidence() {
        assertBatchStatus("VALID", false, List.of(
                new NoteClaim("Section", "Point", "待确认", List.of())));
    }

    private static void assertBatchStatus(String expected, boolean forceFailBatch, List<NoteClaim> claims) {
        HarnessContext ctx = new HarnessContext("run-test", List.of(1L), forceFailBatch);
        ctx.putState("batches", List.of(new ClaimBatch("b1", claims, null)));

        new CriticAgent().execute(ctx);

        assertEquals(Map.of("b1", expected), ctx.getState("criticResult"));
        assertEquals(List.of(new ClaimBatch("b1", claims, expected)), ctx.getState("batches"));
    }
}
