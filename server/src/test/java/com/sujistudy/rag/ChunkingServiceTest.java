package com.sujistudy.rag;

import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkingServiceTest {

    private final ChunkingService service = new ChunkingService();

    @ParameterizedTest
    @ValueSource(strings = {"。", "！", "？", "；", "\n", "\r\n"})
    void endsDocumentWindowAtSentenceBoundaryAndKeepsFiftyCharacters(String separator) {
        String firstSentence = "甲".repeat(179) + separator;
        String secondSentence = "乙".repeat(129) + "。";
        MaterialBlock block = block(firstSentence + secondSentence);

        List<Chunk> chunks = service.chunkBlocks(List.of(block));

        assertThat(chunks).extracting(Chunk::text).containsExactly(firstSentence,
                firstSentence.substring(firstSentence.length() - 50) + secondSentence);
        assertThat(chunks).extracting(Chunk::id)
                .containsExactly(id("BLOCK:21:38"), id("BLOCK:21:38:1"));
        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(chunk.materialId()).isEqualTo(21L);
            assertThat(chunk.chunkType()).isEqualTo(ChunkType.BLOCK);
            assertThat(chunk.sourceId()).isEqualTo(38L);
            assertThat(chunk.locator()).isEqualTo(new Locator(4, null, 7, null, null));
        });
        assertThat(service.chunkBlocks(List.of(block))).isEqualTo(chunks);
    }

    @Test
    void packsMultipleSentencesWithinThreeHundredCharacters() {
        String firstSentence = "甲".repeat(99) + "。";
        String secondSentence = "乙".repeat(199) + "！";
        String tail = "丙".repeat(60);

        assertThat(service.chunkBlocks(List.of(block(firstSentence + secondSentence + tail))))
                .extracting(Chunk::text)
                .containsExactly(firstSentence + secondSentence, secondSentence.substring(150) + tail);
    }

    @Test
    void hardSplitsLongSentenceByCodePointWithoutLosingText() {
        int[] codePoints = IntStream.range(0x20000, 0x20000 + 630).toArray();
        MaterialBlock block = block(new String(codePoints, 0, codePoints.length));

        assertThat(service.chunkBlocks(List.of(block))).extracting(Chunk::text).containsExactly(
                new String(codePoints, 0, 300),
                new String(codePoints, 250, 300),
                new String(codePoints, 500, 130));
    }

    @Test
    void keepsLongVideoSegmentInOneChunk() {
        String text = "这段语音没有二次切分。".repeat(70);

        assertThat(service.chunkSegments(List.of(segment(text)))).containsExactly(
                new Chunk(id("SEGMENT:21:38"), 21L, ChunkType.SEGMENT, 38L, text,
                        new Locator(null, null, null, 3_000L, 9_000L)));
    }

    @Test
    void skipsNullAndWhitespaceOnlyText() {
        String blank = " \t\n\u3000\u00a0";
        assertThat(service.chunkBlocks(List.of(block(null), block(""), block(blank)))).isEmpty();
        assertThat(service.chunkSegments(List.of(segment(null), segment(""), segment(blank)))).isEmpty();
    }

    private static MaterialBlock block(String text) {
        MaterialBlock block = new MaterialBlock();
        block.setId(38L);
        block.setMaterialId(21L);
        block.setPageNo(4);
        block.setBlockIndex(7);
        block.setText(text);
        return block;
    }

    private static VideoSegment segment(String text) {
        VideoSegment segment = new VideoSegment();
        segment.setId(38L);
        segment.setMaterialId(21L);
        segment.setStartMs(3_000L);
        segment.setEndMs(9_000L);
        segment.setText(text);
        return segment;
    }

    private static UUID id(String name) {
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }
}
