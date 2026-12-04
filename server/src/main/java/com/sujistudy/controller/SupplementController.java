package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.supplement.SupplementException;
import com.sujistudy.supplement.SupplementMode;
import com.sujistudy.supplement.SupplementService;
import com.sujistudy.supplement.SupplementView;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/harness")
public class SupplementController {
    private final SupplementService supplements;

    public SupplementController(SupplementService supplements) {
        this.supplements = supplements;
    }

    @PostMapping("/runs/{runId}/points/{pointId}/supplement")
    public SupplementView supplement(@PathVariable("runId") String runId, @PathVariable("pointId") Long pointId,
                                     @RequestBody SupplementRequest request) {
        return supplements.create(runId, pointId, UserContext.require(), mode(request.mode()));
    }

    private static SupplementMode mode(String value) {
        if (value != null) {
            try {
                return SupplementMode.valueOf(value);
            } catch (IllegalArgumentException ignored) {
                // 参数错误使用固定提示。
            }
        }
        throw new IllegalArgumentException("请选择有效的 AI 补充方式");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidBody() {
        return Map.of("error", "请求体必须是有效的 JSON 对象");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequest(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound(MaterialNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(SupplementException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Map<String, String> supplementFailed(SupplementException exception) {
        return Map.of("error", exception.getMessage());
    }

    public record SupplementRequest(String mode) {
    }
}
