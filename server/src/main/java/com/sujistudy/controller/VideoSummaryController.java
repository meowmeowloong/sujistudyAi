package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.VideoSummaryService;
import com.sujistudy.service.VideoSummaryService.SummaryView;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/materials/{id}/summary")
public class VideoSummaryController {

    private final MaterialService materialService;
    private final VideoSummaryService summaryService;

    public VideoSummaryController(MaterialService materialService, VideoSummaryService summaryService) {
        this.materialService = materialService;
        this.summaryService = summaryService;
    }

    @GetMapping
    public SummaryView get(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return summaryService.get(id);
    }

    @PostMapping("/regenerate")
    public SummaryView regenerate(@PathVariable("id") Long id) {
        Material material = materialService.requireOwned(id, UserContext.require());
        if (material.getMaterialType() != MaterialType.VIDEO) {
            throw new IllegalArgumentException("只有视频材料可以生成总结。");
        }
        summaryService.generate(id);
        return summaryService.get(id);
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
}
