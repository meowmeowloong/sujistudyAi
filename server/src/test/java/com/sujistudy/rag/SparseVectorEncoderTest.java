package com.sujistudy.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SparseVectorEncoderTest {

    @Test
    void encodesChineseBigramsUnigramsAndNormalizedTfWeights() {
        SparseVector vector = SparseVectorEncoder.encode("网络协议网络");

        assertThat(vector.indices()).isNotEmpty().allMatch(index -> index >= 0 && index <= 0x7fffffff);
        assertThat(vector.indices()).isSorted().doesNotHaveDuplicates();
        assertThat(vector.values()).hasSameSizeAs(vector.indices())
                .allMatch(value -> value > 0.0f && Float.isFinite(value));
        double squaredNorm = vector.values().stream().mapToDouble(value -> value * value).sum();
        assertThat(squaredNorm).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-5));

        SparseVector repeated = SparseVectorEncoder.encode("网络");
        SparseVector once = SparseVectorEncoder.encode("网");
        assertThat(vector.size()).isGreaterThan(once.size());
        assertThat(repeated.values().stream().mapToDouble(v -> v * v).sum())
                .isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-5));
        assertThat(SparseVectorEncoder.encode("网络协议网络")).isEqualTo(vector);
    }

    @Test
    void givesRepeatedTermsHigherNormalizedWeightThanSingleOccurrences() {
        SparseVector repeated = SparseVectorEncoder.encode("TCP TCP TCP");
        SparseVector single = SparseVectorEncoder.encode("TCP UDP");

        assertThat(repeated.indices()).hasSize(1);
        assertThat(repeated.values()).containsExactly(1.0f);
        assertThat(single.indices()).hasSize(2);
        assertThat(single.values()).allMatch(value -> value > 0.0f && value < 1.0f);
    }

    @Test
    void treatsEnglishAndDigitsAsCaseInsensitiveNormalizedTerms() {
        assertThat(SparseVectorEncoder.encode("TCP/IP 2.0")).isEqualTo(SparseVectorEncoder.encode("tcp ip 2 0"));
        assertThat(SparseVectorEncoder.encode("三次握手")).isNotEqualTo(SparseVectorEncoder.encode("四次挥手"));
        assertThat(SparseVectorEncoder.encode("RTT")).isNotEqualTo(SparseVectorEncoder.encode("RTO"));
    }

    @Test
    void separatesChineseRunsWithPunctuationWithoutCrossingBigrams() {
        SparseVector separated = SparseVectorEncoder.encode("网络，协议");
        SparseVector together = SparseVectorEncoder.encode("网络协议");

        assertThat(separated.indices()).isNotEqualTo(together.indices());
        assertThat(separated.indices()).doesNotHaveDuplicates();
    }

    @Test
    void handlesUnicodeCodePointsAndNullSafely() {
        SparseVector emoji = SparseVectorEncoder.encode("😀 TCP 三次握手");
        assertThat(emoji.indices()).allMatch(index -> index >= 0);
        assertThat(emoji.values()).allMatch(value -> value > 0.0f);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n", "，。！？", "   \r\n  "})
    void returnsEmptyVectorForBlankOrPunctuationOnlyText(String text) {
        assertThat(SparseVectorEncoder.encode(text)).isEqualTo(SparseVector.empty());
        assertThat(SparseVectorEncoder.encode(text).isEmpty()).isTrue();
    }

    @Test
    void sparseVectorRejectsMismatchedIndexAndValueLengths() {
        assertThatThrownBy(() -> new SparseVector(List.of(1, 2), List.of(0.5f)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new SparseVector(new int[]{3, 4}, new float[]{0.6f, 0.8f}).size()).isEqualTo(2);
        assertThat(new HashSet<>(SparseVectorEncoder.encode("协议").indices())).isNotEmpty();
    }
}
