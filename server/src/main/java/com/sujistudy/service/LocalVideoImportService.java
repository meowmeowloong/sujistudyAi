package com.sujistudy.service;

import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.storage.LocalStorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@Profile("desktop")
public class LocalVideoImportService {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocalVideoImportService.class);
    private static final int MAX_TITLE_CODE_POINTS = 200;
    private static final long MAX_ZIP_BYTES = 100 * 1024 * 1024L;
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("mp4", "mkv", "mov", "webm", "avi", "m4v");
    private static final Set<String> ALLOWED_DOCUMENT_EXTENSIONS = Set.of(
            "pdf", "ppt", "pptx", "doc", "docx", "md", "markdown", "txt",
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "zip");
    private static final Set<String> ALLOWED_TYPES = Set.of(
            "VIDEO", "LECTURE_PDF", "SLIDE", "PAST_EXAM", "QUIZ", "ASSIGNMENT");

    private final MaterialService materialService;
    private final MaterialMapper materialMapper;
    private final LocalStorageProvider storageProvider;
    private final TaskQueueGateway taskQueueGateway;

    public LocalVideoImportService(MaterialService materialService, MaterialMapper materialMapper,
                                   LocalStorageProvider storageProvider, TaskQueueGateway taskQueueGateway) {
        this.materialService = materialService;
        this.materialMapper = materialMapper;
        this.storageProvider = storageProvider;
        this.taskQueueGateway = taskQueueGateway;
    }

    public Material importLocalVideo(String path, String title, Long userId) {
        Path source = validateLocalVideoPath(path);
        return registerAndEnqueue(source, "VIDEO", title, userId);
    }

    public Material importLocalFile(String path, String requestedType, String title, Long userId) {
        Path source = validateLocalMaterialPath(path);
        String extension = extensionOf(source);
        String resolvedType = resolveMaterialType(requestedType, extension);
        if ("VIDEO".equals(resolvedType) && !ALLOWED_EXTENSIONS.contains(extension)) {
            throw new IllegalArgumentException("视频文件仅支持 mp4、mkv、mov、webm、avi、m4v 格式");
        }
        return registerAndEnqueue(source, resolvedType, title, userId);
    }

    private Material registerAndEnqueue(Path source, String materialType, String title, Long userId) {
        String normalizedTitle = normalizeTitle(title, source, "VIDEO".equals(materialType) ? "本地视频" : "本地材料");
        Material material = materialService.create(materialType, normalizedTitle, userId);
        String extension = extensionOf(source);
        String objectKey = "materials/" + material.getId() + "/local-" + UUID.randomUUID() + "." + extension;

        storageProvider.registerLocalFile(objectKey, source);
        try {
            material.setObjectKey(objectKey);
            material.setLocalSourcePath(source.toString());
            material.setStatus(MaterialPreprocessService.STATUS_PROCESSING);
            material.setPreprocessStage(null);
            material.setPreprocessError(null);
            material.setPreprocessAttempt(0);
            if (materialMapper.updateById(material) != 1) {
                throw new IllegalStateException("更新本地材料失败");
            }
        } catch (RuntimeException exception) {
            try {
                storageProvider.deleteObject(objectKey);
            } catch (RuntimeException cleanupException) {
                exception.addSuppressed(cleanupException);
            }
            throw exception;
        }

        try {
            taskQueueGateway.enqueuePreprocess(material.getId());
        } catch (RuntimeException exception) {
            LOGGER.error("本地材料 {} 预处理入队失败", material.getId(), exception);
            material.setStatus("FAILED");
            material.setPreprocessError("预处理入队失败，请重试");
            materialMapper.updateById(material);
        }
        return material;
    }

    private static Path validateLocalMaterialPath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("请选择本地文件路径");
        }
        Path source;
        try {
            source = Paths.get(path.strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException exception) {
            throw new IllegalArgumentException("本地文件路径无效");
        }
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("本地文件不存在");
        }
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("请选择本地文件，不能是目录");
        }
        if (!Files.isReadable(source)) {
            throw new IllegalArgumentException("本地文件不可读");
        }
        try {
            if (Files.size(source) <= 0) {
                throw new IllegalArgumentException("本地文件为空");
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法读取本地文件大小");
        }
        String extension = extensionOf(source);
        if (!ALLOWED_EXTENSIONS.contains(extension) && !ALLOWED_DOCUMENT_EXTENSIONS.contains(extension)) {
            throw new IllegalArgumentException("暂不支持 ." + extension + " 文件");
        }
        if ("zip".equals(extension)) {
            try {
                if (Files.size(source) > MAX_ZIP_BYTES) {
                    throw new IllegalArgumentException("压缩包体积超过上限（最大 100 MB）");
                }
            } catch (IOException exception) {
                throw new IllegalArgumentException("无法读取压缩包大小");
            }
        }
        return source;
    }

    private static String resolveMaterialType(String requestedType, String extension) {
        if (ALLOWED_EXTENSIONS.contains(extension)) {
            return "VIDEO";
        }
        String normalized = requestedType == null ? "" : requestedType.strip().toUpperCase(Locale.ROOT);
        if (ALLOWED_TYPES.contains(normalized) && !"VIDEO".equals(normalized)) {
            return normalized;
        }
        if ("ppt".equals(extension) || "pptx".equals(extension)) {
            return "SLIDE";
        }
        return "LECTURE_PDF";
    }

    private static Path validateLocalVideoPath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("请填写本地视频文件路径");
        }
        Path source;
        try {
            source = Paths.get(path.strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException exception) {
            throw new IllegalArgumentException("本地视频文件路径无效");
        }
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("本地视频文件不存在");
        }
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("请选择本地视频文件，不能是目录");
        }
        if (!Files.isReadable(source)) {
            throw new IllegalArgumentException("本地视频文件不可读");
        }
        try {
            if (Files.size(source) <= 0) {
                throw new IllegalArgumentException("本地视频文件为空");
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法读取本地视频文件大小");
        }
        String extension = extensionOf(source);
        if (!ALLOWED_EXTENSIONS.contains(extension)) {
            throw new IllegalArgumentException("仅支持 mp4、mkv、mov、webm、avi、m4v 格式的本地视频");
        }
        return source;
    }

    private static String extensionOf(Path source) {
        Path fileName = source.getFileName();
        String name = fileName == null ? "" : fileName.toString();
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String normalizeTitle(String requested, Path source, String fallback) {
        String title = requested == null ? "" : requested.strip();
        if (title.isEmpty()) {
            Path fileName = source.getFileName();
            title = fileName == null ? "" : fileName.toString().strip();
        }
        if (title.isEmpty()) {
            title = fallback;
        }
        if (title.codePointCount(0, title.length()) > MAX_TITLE_CODE_POINTS) {
            return title.substring(0, title.offsetByCodePoints(0, MAX_TITLE_CODE_POINTS));
        }
        return title;
    }
}
