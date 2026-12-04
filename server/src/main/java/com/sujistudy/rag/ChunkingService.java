package com.sujistudy.rag;

import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class ChunkingService {

    private static final int WINDOW_SIZE = 300;
    private static final int OVERLAP = 50;

    public List<Chunk> chunkBlocks(List<MaterialBlock> blocks) {
        List<Chunk> chunks = new ArrayList<>();
        for (MaterialBlock block : blocks) {
            if (!isBlank(block.getText())) {
                appendBlockChunks(block, chunks);
            }
        }
        return chunks;
    }

    public List<Chunk> chunkSegments(List<VideoSegment> segments) {
        List<Chunk> chunks = new ArrayList<>();
        for (VideoSegment segment : segments) {
            String text = segment.getText();
            if (isBlank(text)) {
                continue;
            }
            long materialId = segment.getMaterialId();
            long sourceId = segment.getId();
            Locator locator = new Locator(null, null, null, segment.getStartMs(), segment.getEndMs());
            chunks.add(new Chunk(chunkId(ChunkType.SEGMENT, materialId, sourceId, 0),
                    materialId, ChunkType.SEGMENT, sourceId, text, locator));
        }
        return chunks;
    }

    private static void appendBlockChunks(MaterialBlock block, List<Chunk> chunks) {
        long materialId = block.getMaterialId();
        long sourceId = block.getId();
        Locator locator = new Locator(block.getPageNo(), block.getSlideNo(), block.getBlockIndex(), null, null);
        int[] characters = block.getText().codePoints().toArray();
        int start = 0;
        int window = 0;
        while (start < characters.length) {
            int limit = Math.min(start + WINDOW_SIZE, characters.length);
            int end = limit == characters.length ? limit : windowEnd(characters, start, limit);
            String text = new String(characters, start, end - start);
            if (!isBlank(text)) {
                chunks.add(new Chunk(chunkId(ChunkType.BLOCK, materialId, sourceId, window),
                        materialId, ChunkType.BLOCK, sourceId, text, locator));
                window++;
            }
            if (end == characters.length) {
                break;
            }
            start = end - OVERLAP;
        }
    }

    private static int windowEnd(int[] characters, int start, int limit) {
        // 窗口必须越过上一窗口带来的重叠，才能确保每轮推进。
        for (int end = limit; end > start + OVERLAP; end--) {
            int last = characters[end - 1];
            if (last == '。' || last == '！' || last == '？' || last == '；' || last == '\n'
                    || (last == '\r' && characters[end] != '\n')) {
                return end;
            }
        }
        return limit;
    }

    private static UUID chunkId(ChunkType type, long materialId, long sourceId, int window) {
        String name = type + ":" + materialId + ":" + sourceId;
        if (window > 0) {
            name += ":" + window;
        }
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isBlank(String text) {
        return text == null || text.codePoints().allMatch(
                character -> Character.isWhitespace(character) || Character.isSpaceChar(character));
    }
}
