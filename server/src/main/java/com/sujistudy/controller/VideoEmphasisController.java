package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.VideoEmphasisService;
import com.sujistudy.service.VideoEmphasisService.EmphasisView;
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
@RequestMapping("/api/materials/{id}/emphasis")
public class VideoEmphasisController {

    private final MaterialService materialService;
    private final VideoEmphasisService emphasisService;

    public VideoEmphasisController(MaterialService materialService, VideoEmphasisService emphasisService) {
        this.materialService = materialService;
        this.emphasisService = emphasisService;
    }

    @GetMapping
    public EmphasisView get(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return emphasisService.get(id);
    }

    @PostMapping("/regenerate")
    public EmphasisView regenerate(@PathVariable("id") Long id) {
        Material material = materialService.requireOwned(id, UserContext.require());
        if (material.getMaterialType() != MaterialType.VIDEO) {
            throw new IllegalArgumentException("只有视频材料可以提炼课堂重点。");
        }
        emphasisService.generate(id);
        return emphasisService.get(id);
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
