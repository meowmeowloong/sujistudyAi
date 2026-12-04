package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.videoimport.VideoImportException;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import com.sujistudy.videoimport.VideoUrlImportService;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/materials")
public class VideoUrlImportController {

    private final VideoUrlImportService importService;

    public VideoUrlImportController(VideoUrlImportService importService) {
        this.importService = importService;
    }

    @PostMapping("/import-video")
    @ResponseStatus(HttpStatus.CREATED)
    public Material importVideo(@RequestBody ImportVideoRequest request) {
        return importService.importVideo(request.url(), request.title(), UserContext.require());
    }

    @ExceptionHandler(VideoImportUnsupportedException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> unsupported(VideoImportUnsupportedException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler({VideoImportException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(RuntimeException exception) {
        String message = exception.getMessage();
        return Map.of("error", message == null || message.isBlank() ? "视频导入失败" : message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequestBody() {
        return Map.of("error", "请求体必须是有效的 JSON 对象");
    }

    public record ImportVideoRequest(String url, String title) {
    }
}
