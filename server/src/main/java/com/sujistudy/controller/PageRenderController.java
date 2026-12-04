package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PdfPageRenderService;
import com.sujistudy.service.PdfPageRenderService.PageRenderResult;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/materials")
public class PageRenderController {

    private final PdfPageRenderService pdfPageRenderService;
    private final MaterialService materialService;

    public PageRenderController(PdfPageRenderService pdfPageRenderService, MaterialService materialService) {
        this.pdfPageRenderService = pdfPageRenderService;
        this.materialService = materialService;
    }

    @PostMapping("/{id}/render-pages")
    public PageRenderResult renderPages(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return pdfPageRenderService.renderPages(id);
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
