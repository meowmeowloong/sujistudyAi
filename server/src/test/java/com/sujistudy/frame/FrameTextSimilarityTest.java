package com.sujistudy.frame;

import com.sujistudy.service.FrameOcrService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameTextSimilarityTest {
    @Test
    void comparesBigramSets() throws ReflectiveOperationException {
        var similarity = FrameOcrService.class.getDeclaredMethod("similarity", String.class, String.class);
        similarity.setAccessible(true);
        assertEquals(1.0, similarity.invoke(null, "abcdef", "abcdef"));
        assertEquals(0.0, similarity.invoke(null, "abcdef", "uvwxyz"));
        assertTrue((double) similarity.invoke(null, "abcdefghijklmnop", "abcdefghijklmnopq") > 0.85);
    }
}
