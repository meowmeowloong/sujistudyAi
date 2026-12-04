package com.sujistudy.extract;

import java.util.List;

public interface QuestionExtractor {

    List<ExtractedQuestion> extract(String text);
}
