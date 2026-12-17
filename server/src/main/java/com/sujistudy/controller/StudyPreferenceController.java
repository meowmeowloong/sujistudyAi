package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.service.StudyPreferenceService;
import com.sujistudy.service.StudyPreferenceService.StudyPreferenceView;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
public class StudyPreferenceController {
    private static final String PREFERENCES = "/api/assistant/preferences";

    private final StudyPreferenceService preferences;

    public StudyPreferenceController(StudyPreferenceService preferences) {
        this.preferences = preferences;
    }

    @GetMapping(PREFERENCES)
    public List<StudyPreferenceView> list() {
        return preferences.list(UserContext.require());
    }

    @PutMapping(PREFERENCES)
    public StudyPreferenceView confirm(@RequestBody(required = false) StudyPreferenceRequest request) {
        Long userId = UserContext.require();
        if (request == null) {
            throw new IllegalArgumentException("请提供有效的偏好内容。");
        }
        return preferences.confirm(userId, request.prefKey(), request.prefValue(), request.confirmed());
    }

    @DeleteMapping(PREFERENCES + "/{prefKey}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable("prefKey") String prefKey) {
        preferences.delete(UserContext.require(), prefKey);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> invalidBody() {
        return jsonError(HttpStatus.BAD_REQUEST, "请求格式不正确，请检查偏好内容。");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return jsonError(HttpStatus.BAD_REQUEST, exception.getMessage());
    }

    private static ResponseEntity<Map<String, String>> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", Objects.toString(message, "")));
    }

    public record StudyPreferenceRequest(String prefKey, String prefValue, Boolean confirmed) {
    }
}
