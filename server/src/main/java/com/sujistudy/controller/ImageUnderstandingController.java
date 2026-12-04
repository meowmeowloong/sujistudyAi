package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.ImageUnderstandingService;
import com.sujistudy.service.ImageUnderstandingService.DescribeResult;
import com.sujistudy.service.MaterialService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/materials")
public class ImageUnderstandingController {

    private final ImageUnderstandingService imageUnderstandingService;
    private final MaterialService materialService;

    public ImageUnderstandingController(ImageUnderstandingService imageUnderstandingService,
                                        MaterialService materialService) {
        this.imageUnderstandingService = imageUnderstandingService;
        this.materialService = materialService;
    }

    @PostMapping("/{id}/describe-images")
    public DescribeResult describeImages(@PathVariable("id") Long id,
                                         @RequestParam(value = "limit", required = false) Integer limit) {
        materialService.requireOwned(id, UserContext.require());
        return imageUnderstandingService.describeImages(id, limit);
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
        return Map.of("error", exception.getMessage());
    }
}
