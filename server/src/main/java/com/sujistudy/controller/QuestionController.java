package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Question;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.QuestionExtractionService;
import com.sujistudy.service.QuestionExtractionService.QuestionExtractionResult;
import com.sujistudy.service.QuestionImageOcrService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/materials")
public class QuestionController {

    private final QuestionExtractionService questionExtractionService;
    private final MaterialService materialService;
    private final QuestionImageOcrService questionImageOcrService;

    public QuestionController(QuestionExtractionService questionExtractionService, MaterialService materialService,
                             QuestionImageOcrService questionImageOcrService) {
        this.questionExtractionService = questionExtractionService;
        this.materialService = materialService;
        this.questionImageOcrService = questionImageOcrService;
    }

    @PostMapping("/{id}/extract-questions")
    public QuestionExtractionResult extract(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return questionExtractionService.extract(id);
    }

    @GetMapping("/{id}/questions")
    public List<Question> listQuestions(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return questionExtractionService.listQuestions(id);
    }

    @PostMapping("/{id}/questions/{questionId}/ocr-images")
    public QuestionImageOcrService.OcrResult recognizeQuestionImages(@PathVariable("id") Long id,
                                                                     @PathVariable("questionId") Long questionId) {
        materialService.requireOwned(id, UserContext.require());
        return questionImageOcrService.recognizeQuestionImages(id, questionId);
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> materialNotFound(MaterialNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Map<String, String> illegalState(IllegalStateException exception) {
        return Map.of("error", exception.getMessage() == null ? "题目图片识别失败" : exception.getMessage());
    }
}
