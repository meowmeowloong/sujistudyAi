package com.sujistudy.rag;

import java.util.UUID;

public record Chunk(UUID id, long materialId, ChunkType chunkType, long sourceId, String text, Locator locator) {

    public enum ChunkType {
        BLOCK,
        SEGMENT
    }

    public record Locator(Integer pageNo, Integer slideNo, Integer blockIndex, Long startMs, Long endMs) {
    }
}
