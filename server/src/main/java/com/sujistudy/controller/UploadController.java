package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.service.UploadService;
import com.sujistudy.service.UploadService.ActiveUpload;
import com.sujistudy.service.UploadService.UploadStatus;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/uploads")
public class UploadController {

    private final UploadService uploadService;

    public UploadController(UploadService uploadService) {
        this.uploadService = uploadService;
    }

    @PostMapping("/init")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> init(@RequestBody InitUploadRequest request) {
        UploadSession session = uploadService.createSession(request.materialId(), request.totalParts(),
                UserContext.require());
        return Map.of("uploadId", session.getUploadId(), "totalParts", session.getTotalParts());
    }

    @PutMapping("/{uploadId}/parts/{partNo}")
    public Map<String, Object> uploadPart(@PathVariable("uploadId") String uploadId,
                                          @PathVariable("partNo") int partNo,
                                          @RequestPart("file") MultipartFile file) throws IOException {
        try (InputStream in = file.getInputStream()) {
            uploadService.uploadPart(uploadId, partNo, in, file.getSize(), file.getContentType(),
                    UserContext.require());
        }
        return Map.of("partNo", partNo, "received", true);
    }

    @PostMapping("/{uploadId}/complete")
    public Map<String, String> complete(@PathVariable("uploadId") String uploadId) {
        return Map.of("objectKey", uploadService.complete(uploadId, UserContext.require()));
    }

    @GetMapping("/active")
    public List<ActiveUpload> activeUploads() {
        return uploadService.listActiveUploads(UserContext.require());
    }

    @GetMapping("/{uploadId}")
    public UploadStatus status(@PathVariable("uploadId") String uploadId) {
        return uploadService.status(uploadId, UserContext.require());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", Objects.toString(exception.getMessage(), "上传参数无效"));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequestBody() {
        return Map.of("error", "请求体必须是有效的 JSON 对象，且字段类型正确");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidPartNumber() {
        return Map.of("error", "分片号必须是有效的整数");
    }

    @ExceptionHandler({MissingServletRequestPartException.class, MultipartException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidFile() {
        return Map.of("error", "请通过 multipart/form-data 提交 file 文件字段");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> uploadTooLarge() {
        return Map.of("error", "分片不得超过 50MB，请求不得超过 60MB");
    }

    public record InitUploadRequest(Long materialId, int totalParts) {
    }
}
