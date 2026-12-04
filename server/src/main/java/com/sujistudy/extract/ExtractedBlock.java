package com.sujistudy.extract;

public record ExtractedBlock(String blockType, Integer pageNo, Integer slideNo, int blockIndex, String text) {
}
