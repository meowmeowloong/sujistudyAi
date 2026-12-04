package com.sujistudy.extract;

import java.util.List;

public record ExtractedQuestion(
        String questionNo,
        String questionType,
        String section,
        String stem,
        List<Option> options,
        String answer,
        List<String> imageRefs,
        Integer pageNo,
        Integer slideNo,
        int blockIndex) {
}
