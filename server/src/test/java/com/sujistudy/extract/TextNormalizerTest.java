package com.sujistudy.extract;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TextNormalizerTest {
    @Test
    void normalizesCjkRadicals() {
        assertEquals("比特率、网络、力、口", TextNormalizer.normalize("⽐特率、⽹络、⼒、⼝"));
    }

    @Test
    void replacesAsciiPeriodsOnlyBetweenHanCharacters() {
        assertEquals("实通信。除 𠀀。口 1.2 甲.A A.乙", TextNormalizer.normalize("实通信.除 𠀀.⼝ 1.2 甲.A A.乙"));
    }

    @Test
    void preservesFullWidthCharactersAndNull() {
        assertEquals("甲．乙，丙。Ａ：丁（戊）", TextNormalizer.normalize("甲．乙，丙。Ａ：丁（戊）"));
        assertNull(TextNormalizer.normalize(null));
    }
}
