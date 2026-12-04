package com.sujistudy.controller;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.extract.DocumentFormat;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.storage.StorageProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/materials")
public class MaterialPreviewController {

    private static final Pattern BYTE_RANGE = Pattern.compile("bytes=([0-9]+)-([0-9]*)");
    private static final long HEADER_PROBE_BYTES = 4096L;
    private static final String HEADER_X_ACCEL_REDIRECT = "X-Accel-Redirect";
    private static final String DEFAULT_DELIVERY_MODE = "jvm";
    private static final String DEFAULT_ACCEL_PREFIX = "/_minio_internal";
    private static final int DEFAULT_PRESIGNED_TTL_SECONDS = 300;
    private static final MediaType VIDEO_MP4 = MediaType.valueOf("video/mp4");
    private static final MediaType TEXT_MARKDOWN_UTF8 = new MediaType("text", "markdown", StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final MaterialService materialService;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final String videoDeliveryMode;
    private final String videoAccelPrefix;
    private final int presignedTtlSeconds;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public MaterialPreviewController(MaterialService materialService, MaterialBlockMapper materialBlockMapper,
                                     StorageProvider storageProvider) {
        this(materialService, materialBlockMapper, storageProvider,
                DEFAULT_DELIVERY_MODE, DEFAULT_ACCEL_PREFIX, DEFAULT_PRESIGNED_TTL_SECONDS);
    }

    @Autowired
    public MaterialPreviewController(
            MaterialService materialService,
            MaterialBlockMapper materialBlockMapper,
            StorageProvider storageProvider,
            @Value("${SUJISTUDY_VIDEO_DELIVERY_MODE:jvm}") String videoDeliveryMode,
            @Value("${SUJISTUDY_VIDEO_ACCEL_PREFIX:/_minio_internal}") String videoAccelPrefix,
            @Value("${SUJISTUDY_VIDEO_PRESIGNED_TTL_SECONDS:300}") int presignedTtlSeconds) {
        this.materialService = materialService;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.videoDeliveryMode = normalizeDeliveryMode(videoDeliveryMode);
        this.videoAccelPrefix = videoAccelPrefix;
        this.presignedTtlSeconds = presignedTtlSeconds;
    }

    @GetMapping("/{id}/pages/{pageNo}")
    public ResponseEntity<byte[]> page(@PathVariable("id") Long id, @PathVariable("pageNo") int pageNo) {
        materialService.requireOwned(id, UserContext.require());
        MaterialBlock block = materialBlockMapper.selectOne(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, id)
                .eq(MaterialBlock::getBlockType, "IMAGE")
                .eq(MaterialBlock::getPageNo, pageNo)
                .last("limit 1"));
        if (block == null) {
            throw new MaterialNotFoundException("页面未渲染：" + pageNo);
        }

        String metadata = block.getText();
        if (metadata == null || metadata.isBlank()) {
            throw new MaterialNotFoundException("页面元数据缺失");
        }
        JsonNode objectKey;
        try {
            objectKey = objectMapper.readTree(metadata).path("objectKey");
        } catch (JsonProcessingException exception) {
            throw new MaterialNotFoundException("页面元数据缺失");
        }
        if (!objectKey.isTextual() || objectKey.textValue().isBlank()) {
            throw new MaterialNotFoundException("页面元数据缺失");
        }

        byte[] bytes = readObject(objectKey.textValue(), "读取页面图片失败");
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(bytes);
    }

    @GetMapping("/{id}/content")
    public ResponseEntity<?> content(@PathVariable("id") Long id,
                                     @RequestHeader(value = "Range", required = false) String rangeHeader) {
        Material material = materialService.requireOwned(id, UserContext.require());
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        if (material.getMaterialType() == MaterialType.VIDEO) {
            return deliverVideo(material, objectKey, rangeHeader);
        }
        return streamContent(material, objectKey, rangeHeader, null);
    }

    private ResponseEntity<?> deliverVideo(Material material, String objectKey, String rangeHeader) {
        int ttl = presignedTtlSeconds > 0 ? presignedTtlSeconds : DEFAULT_PRESIGNED_TTL_SECONDS;
        if ("accel".equals(videoDeliveryMode)) {
            String target = storageProvider.internalPresignedPath(objectKey, Duration.ofSeconds(ttl));
            if (target == null || target.isBlank()) {
                target = storageProvider.internalPath(objectKey);
            }
            if (target != null && !target.isBlank()) {
                String redirectPath = buildSafeAccelRedirect(videoAccelPrefix, target);
                return ResponseEntity.ok()
                        .header(HEADER_X_ACCEL_REDIRECT, redirectPath)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                        .contentType(VIDEO_MP4)
                        .build();
            }
        } else if ("presigned".equals(videoDeliveryMode)) {
            String presignedUrl = storageProvider.presignedGetUrl(objectKey, Duration.ofSeconds(ttl));
            if (presignedUrl != null && !presignedUrl.isBlank()) {
                if (hasUnsafeQueryOrUrlChar(presignedUrl)) {
                    throw new IllegalArgumentException("非法预签名地址");
                }
                return ResponseEntity.status(HttpStatus.FOUND)
                        .header(HttpHeaders.LOCATION, presignedUrl)
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                        .build();
            }
        }
        return streamContent(material, objectKey, rangeHeader, VIDEO_MP4);
    }

    private static String buildSafeAccelRedirect(String prefix, String target) {
        String safePrefix = sanitizeAccelPrefix(prefix);
        int queryIndex = target.indexOf('?');
        String pathPart = queryIndex >= 0 ? target.substring(0, queryIndex) : target;
        String safePath = sanitizeInternalPath(pathPart);
        if (queryIndex < 0) {
            return safePrefix + "/" + safePath;
        }
        String queryPart = target.substring(queryIndex + 1);
        if (queryPart.isEmpty() || hasUnsafeQueryChar(queryPart)) {
            throw new IllegalArgumentException("非法内部对象查询参数");
        }
        return safePrefix + "/" + safePath + "?" + queryPart;
    }

    private static String normalizeDeliveryMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return DEFAULT_DELIVERY_MODE;
        }
        String normalized = mode.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "accel", "presigned", "jvm" -> normalized;
            default -> DEFAULT_DELIVERY_MODE;
        };
    }

    private static String sanitizeAccelPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("非法加速前缀");
        }
        String trimmed = prefix.strip();
        if (!trimmed.startsWith("/") || hasUnsafePathChar(trimmed)) {
            throw new IllegalArgumentException("非法加速前缀");
        }
        List<String> segments = parseSafeSegments(trimmed, "非法加速前缀");
        return "/" + String.join("/", segments);
    }

    private static String sanitizeInternalPath(String path) {
        if (path == null || path.isBlank() || hasUnsafePathChar(path)) {
            throw new IllegalArgumentException("非法内部对象路径");
        }
        List<String> segments = parseSafeSegments(path.strip(), "非法内部对象路径");
        return String.join("/", segments);
    }

    private static List<String> parseSafeSegments(String value, String errorMessage) {
        List<String> segments = new ArrayList<>();
        for (String raw : value.split("/")) {
            if (raw.isEmpty()) {
                continue;
            }
            if (".".equals(raw) || "..".equals(raw)) {
                throw new IllegalArgumentException(errorMessage);
            }
            segments.add(raw);
        }
        if (segments.isEmpty()) {
            throw new IllegalArgumentException(errorMessage);
        }
        return segments;
    }

    private static boolean hasUnsafePathChar(String value) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch < 0x20 || ch == 0x7F || ch == '\\' || ch == '%' || ch == '?' || ch == '#') {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUnsafeQueryChar(String value) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch <= 0x20 || ch == 0x7F || ch == '?' || ch == '#' || Character.isWhitespace(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUnsafeQueryOrUrlChar(String value) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch <= 0x20 || ch == 0x7F || Character.isWhitespace(ch)) {
                return true;
            }
        }
        return false;
    }

    // 按对象大小与 Range 头分段流式输出，避免把整个对象读进 Java 堆。
    private ResponseEntity<?> streamContent(Material material, String objectKey, String rangeHeader,
                                            MediaType fixedMediaType) {
        long total = storageProvider.objectSize(objectKey);
        if (rangeHeader == null || rangeHeader.isBlank()) {
            MediaType mediaType = fixedMediaType != null ? fixedMediaType : detectMediaType(material, objectKey, total);
            return ResponseEntity.ok().header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .contentLength(total)
                    .contentType(mediaType)
                    .body(new InputStreamResource(storageProvider.getObject(objectKey)));
        }

        Matcher range = BYTE_RANGE.matcher(rangeHeader.strip());
        if (total == 0 || !range.matches()) {
            return rangeNotSatisfiable(total);
        }

        long start;
        long end;
        try {
            start = Long.parseLong(range.group(1));
            String endValue = range.group(2);
            end = endValue.isEmpty() ? total - 1 : Long.parseLong(endValue);
        } catch (NumberFormatException exception) {
            return rangeNotSatisfiable(total);
        }
        if (start >= total || start > end) {
            return rangeNotSatisfiable(total);
        }
        end = Math.min(end, total - 1);
        long length = end - start + 1;
        MediaType mediaType = fixedMediaType != null ? fixedMediaType : detectMediaType(material, objectKey, total);

        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total)
                .contentLength(length)
                .contentType(mediaType)
                .body(new InputStreamResource(storageProvider.getObject(objectKey, start, length)));
    }

    private MediaType detectMediaType(Material material, String objectKey, long total) {
        if (total <= 0) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        long headLength = Math.min(HEADER_PROBE_BYTES, total);
        try (InputStream headStream = storageProvider.getObject(objectKey, 0L, headLength)) {
            if (headStream == null) {
                return fallbackMediaType(material, objectKey);
            }
            MediaType detected = contentType(headStream.readNBytes((int) headLength));
            return MediaType.APPLICATION_OCTET_STREAM.equals(detected) ? fallbackMediaType(material, objectKey) : detected;
        } catch (IOException exception) {
            throw new IllegalStateException("读取材料失败", exception);
        }
    }

    private MediaType fallbackMediaType(Material material, String objectKey) {
        String key = objectKey == null ? "" : objectKey.strip().toLowerCase(Locale.ROOT);
        String title = material == null || material.getTitle() == null
                ? "" : material.getTitle().strip().toLowerCase(Locale.ROOT);
        if (key.endsWith(".md") || key.endsWith(".markdown")
                || title.endsWith(".md") || title.endsWith(".markdown")) {
            return TEXT_MARKDOWN_UTF8;
        }
        if (key.endsWith(".txt") || title.endsWith(".txt")) {
            return TEXT_PLAIN_UTF8;
        }
        if (material == null) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        if (title.endsWith(".docx")) {
            return MediaType.valueOf(DocumentFormat.DOCX.contentType());
        }
        if (title.endsWith(".pptx")) {
            return MediaType.valueOf(DocumentFormat.PPTX.contentType());
        }
        if (title.endsWith(".pdf")) {
            return MediaType.valueOf(DocumentFormat.PDF.contentType());
        }
        if (material.getMaterialType() == MaterialType.SLIDE) {
            return MediaType.valueOf(DocumentFormat.PPTX.contentType());
        }
        if (material.getMaterialType() == MaterialType.LECTURE_PDF) {
            return MediaType.valueOf(DocumentFormat.PDF.contentType());
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private ResponseEntity<byte[]> rangeNotSatisfiable(long total) {
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + total)
                .body(new byte[0]);
    }

    private byte[] readObject(String objectKey, String errorMessage) {
        try (InputStream in = storageProvider.getObject(objectKey)) {
            return in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException(errorMessage, exception);
        }
    }

    private MediaType contentType(byte[] bytes) {
        try {
            return MediaType.valueOf(DocumentFormat.detect(bytes).contentType());
        } catch (IllegalArgumentException exception) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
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
