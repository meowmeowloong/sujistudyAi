package com.sujistudy.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class MaterialPreprocessService {

    static final String STATUS_PROCESSING = "PROCESSING";
    static final String STATUS_READY = "READY";
    static final String STATUS_FAILED = "FAILED";

    static final String STAGE_TRANSCODE = "TRANSCODE";
    static final String STAGE_TRANSCRIBE = "TRANSCRIBE";
    static final String STAGE_FRAMES = "FRAMES";
    static final String STAGE_SUMMARY = "SUMMARY";
    static final String STAGE_EXTRACT = "EXTRACT";
    static final String STAGE_QUESTIONS = "QUESTIONS";
    static final String STAGE_DONE = "DONE";

    private static final Logger LOGGER = LoggerFactory.getLogger(MaterialPreprocessService.class);
    private static final int MAX_ERROR_LENGTH = 500;

    private final MaterialMapper materialMapper;
    private final StorageProvider storageProvider;
    private final ExtractionService extractionService;
    private final QuestionExtractionService questionExtractionService;
    private final VideoTranscriptionService transcriptionService;
    private final FrameOcrService frameOcrService;
    private final VideoSummaryService summaryService;
    private TaskQueueGateway taskQueueGateway;
    private final MaterialIndexService materialIndexService;
    private final int maxAttempts;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String ffmpeg;
    private final String ffprobe;
    private FfmpegBinaryResolver binaryResolver;
    private ArchiveImportService archiveImportService;
    private PdfPageRenderService pdfPageRenderService;
    private VideoEmphasisService videoEmphasisService;

    public MaterialPreprocessService(MaterialMapper materialMapper, StorageProvider storageProvider,
                                     ExtractionService extractionService,
                                     QuestionExtractionService questionExtractionService,
                                     VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                                     VideoSummaryService summaryService, PreprocessProducer producer,
                                     int maxAttempts, String ffmpeg, String ffprobe) {
        this(materialMapper, storageProvider, extractionService, questionExtractionService, transcriptionService,
                frameOcrService, summaryService, producer, null, maxAttempts, ffmpeg, ffprobe);
    }

    @Autowired
    public MaterialPreprocessService(MaterialMapper materialMapper, StorageProvider storageProvider,
                                     ExtractionService extractionService,
                                     QuestionExtractionService questionExtractionService,
                                     VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                                     VideoSummaryService summaryService, @Nullable PreprocessProducer producer,
                                     MaterialIndexService materialIndexService,
                                     @Value("${spring.rabbitmq.listener.simple.retry.max-attempts:3}") int maxAttempts,
                                     @Value("${SUJISTUDY_FFMPEG_PATH:ffmpeg}") String ffmpeg,
                                     @Value("${SUJISTUDY_FFPROBE_PATH:ffprobe}") String ffprobe) {
        this.materialMapper = materialMapper;
        this.storageProvider = storageProvider;
        this.extractionService = extractionService;
        this.questionExtractionService = questionExtractionService;
        this.transcriptionService = transcriptionService;
        this.frameOcrService = frameOcrService;
        this.summaryService = summaryService;
        this.taskQueueGateway = producer == null ? null : TaskQueueGateway.preprocessOnly(producer);
        this.materialIndexService = materialIndexService;
        this.maxAttempts = maxAttempts;
        this.ffmpeg = ffmpeg;
        this.ffprobe = ffprobe;
    }

    @Autowired(required = false)
    void setArchiveImportService(ArchiveImportService archiveImportService) {
        this.archiveImportService = archiveImportService;
    }

    @Autowired(required = false)
    void setPdfPageRenderService(PdfPageRenderService pdfPageRenderService) {
        this.pdfPageRenderService = pdfPageRenderService;
    }

    @Autowired(required = false)
    void setVideoEmphasisService(VideoEmphasisService videoEmphasisService) {
        this.videoEmphasisService = videoEmphasisService;
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
    }

    @Autowired(required = false)
    public void setFfmpegBinaryResolver(FfmpegBinaryResolver binaryResolver) {
        this.binaryResolver = binaryResolver;
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    public void requeue(Long materialId) {
        int updated = materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .ne(Material::getStatus, STATUS_PROCESSING)
                .set(Material::getStatus, STATUS_PROCESSING)
                .set(Material::getPreprocessStage, null)
                .set(Material::getPreprocessError, null)
                .set(Material::getPreprocessAttempt, 0));
        if (updated == 0) {
            return;
        }
        try {
            if (taskQueueGateway == null) {
                throw new IllegalStateException("预处理任务队列未初始化");
            }
            taskQueueGateway.enqueuePreprocess(materialId);
        } catch (RuntimeException exception) {
            LOGGER.error("材料 {} 预处理入队失败", materialId, exception);
            materialMapper.update(null, enqueueFailureUpdate(materialId));
        }
    }

    public void refreshAfterOcr(Long materialId) {
        if (materialId == null || materialId <= 0) {
            return;
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            return;
        }
        MaterialType type = material.getMaterialType();
        if (type == MaterialType.PAST_EXAM || type == MaterialType.QUIZ || type == MaterialType.ASSIGNMENT) {
            questionExtractionService.extract(materialId);
        } else if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
            questionExtractionService.extractExamplesFromBlocks(material);
        }
        if (materialIndexService != null) {
            try {
                materialIndexService.indexMaterial(materialId);
            } catch (RuntimeException exception) {
                LOGGER.warn("材料 {} OCR 后向量索引刷新失败，待重建", materialId, exception);
            }
        }
    }

    public void refreshAfterOcrPages(Long materialId) {
        refreshAfterOcr(materialId);
    }

    public void process(Long materialId) {
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            return;
        }
        Long previousUserId = UserContext.current();
        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
        Long materialUserId = material.getUserId();
        try {
            if (materialUserId != null) {
                UserContext.set(materialUserId, Objects.equals(materialUserId, previousUserId) && previousOwnKeyRequired);
            }
            processMaterial(materialId, material);
        } finally {
            UserContext.set(previousUserId, previousOwnKeyRequired);
        }
    }

    private void processMaterial(Long materialId, Material material) {
        int attempt = (material.getPreprocessAttempt() == null ? 0 : material.getPreprocessAttempt()) + 1;
        markProcessing(material, attempt);
        try {
            MaterialType type = material.getMaterialType();
            if (type == MaterialType.VIDEO) {
                preprocessVideo(material);
            } else {
                if (archiveImportService != null) {
                    ArchiveImportService.ArchivePrepareResult archive = archiveImportService.prepareUploadedArchive(material);
                    if (archive.split()) {
                        // 容器材料已拆分并删除，后续解析交给拆出的新材料。
                        LOGGER.info("材料 {} 已拆分为 {} 份 Markdown 材料", materialId, archive.materialIds().size());
                        return;
                    }
                }
                if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
                    markStage(materialId, STAGE_EXTRACT);
                    if (extractionService.extract(materialId).blockCount() == 0) {
                        throw new IllegalStateException("未从文档中提取到文本，请检查扫描件或加密文件");
                    }
                    markStage(materialId, STAGE_QUESTIONS);
                    questionExtractionService.extractExamplesFromBlocks(material);
                } else {
                    markStage(materialId, STAGE_QUESTIONS);
                    questionExtractionService.extract(materialId);
                }
            }
            if (materialIndexService != null) {
                try {
                    materialIndexService.indexMaterial(materialId);
                } catch (RuntimeException exception) {
                    LOGGER.warn("材料 {} 向量索引失败，待重建", materialId, exception);
                }
            }
            markReady(material);
            schedulePageRender(material);
        } catch (RuntimeException exception) {
            if (attempt >= maxAttempts) {
                markFailed(materialId, exception);
            }
            throw exception;
        }
    }

    // 解析完成后再异步出图，不放进事务，失败只记日志。
    private void schedulePageRender(Material material) {
        if (pdfPageRenderService == null || material.getMaterialType() == MaterialType.VIDEO) {
            return;
        }
        pdfPageRenderService.renderPagesAsync(material.getId());
    }

    private void preprocessVideo(Material material) {
        markStage(material.getId(), STAGE_TRANSCODE);
        if (material.getObjectKey() == null || material.getObjectKey().isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }
        boolean hasSegments = transcriptionService.hasSegments(material.getId());
        transcodeIfNeeded(material.getObjectKey(), hasSegments);

        if (!hasSegments) {
            markStage(material.getId(), STAGE_TRANSCRIBE);
            transcriptionService.transcribe(material.getId());
        }

        markStage(material.getId(), STAGE_FRAMES);
        frameOcrService.extract(material.getId());

        if (materialMapper.update(null, updateCurrentMaterial(material)
                .set(Material::getPreprocessStage, STAGE_SUMMARY)) == 1) {
            summaryService.generate(material.getId());
            generateEmphasis(material.getId());
        }
    }

    private void generateEmphasis(Long materialId) {
        if (videoEmphasisService == null) {
            return;
        }
        try {
            videoEmphasisService.generate(materialId);
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 的课堂重点提炼失败", materialId, exception);
        }
    }

    private void transcodeIfNeeded(String objectKey, boolean hasSegments) {
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("sujistudy-preprocess-");
            Path input = workDir.resolve("input");
            try (InputStream in = storageProvider.getObject(objectKey)) {
                Files.copy(in, input, StandardCopyOption.REPLACE_EXISTING);
            }

            VideoProbe probe = probe(input);
            if (!probe.hasAudio() && !hasSegments) {
                throw new IllegalStateException("视频没有音频轨");
            }
            if (probe.mp4() && probe.h264() && probe.audioCompatible()) {
                return;
            }

            Path output = workDir.resolve("output.mp4");
            List<String> command = new ArrayList<>(List.of(ffmpegCommand(), "-y", "-nostdin", "-v", "error", "-i",
                    input.toString(),
                    "-c:v", "libx264", "-pix_fmt", "yuv420p"));
            command.addAll(probe.hasAudio() ? List.of("-c:a", "aac") : List.of("-an"));
            command.addAll(List.of("-movflags", "+faststart", output.toString()));
            run(command);
            long size = Files.size(output);
            try (InputStream in = Files.newInputStream(output)) {
                storageProvider.putObject(objectKey, in, size, "video/mp4");
            }
        } catch (IOException exception) {
            throw new IllegalStateException("读写视频文件失败", exception);
        } finally {
            if (workDir != null) {
                try {
                    FileSystemUtils.deleteRecursively(workDir);
                } catch (IOException exception) {
                    LOGGER.warn("清理预处理临时目录 {} 失败", workDir, exception);
                }
            }
        }
    }

    private VideoProbe probe(Path input) {
        String output = run(List.of(ffprobeCommand(), "-v", "error", "-show_entries",
                "stream=codec_type,codec_name:format=format_name", "-of", "json", input.toString()));
        JsonNode root;
        try {
            root = objectMapper.readTree(output);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("ffprobe 输出无法解析", exception);
        }

        boolean hasAudio = false;
        boolean audioCompatible = true;
        boolean hasVideo = false;
        boolean h264 = true;
        for (JsonNode stream : root.path("streams")) {
            String codecType = stream.path("codec_type").asText();
            String codecName = stream.path("codec_name").asText();
            if ("audio".equals(codecType)) {
                hasAudio = true;
                if (!"aac".equals(codecName) && !"mp3".equals(codecName)) {
                    audioCompatible = false;
                }
            } else if ("video".equals(codecType)) {
                hasVideo = true;
                h264 &= "h264".equals(codecName);
            }
        }
        Set<String> formatNames = Set.of(root.path("format").path("format_name").asText().split(","));
        return new VideoProbe(formatNames.contains("mp4"), hasVideo && h264, audioCompatible, hasAudio);
    }

    private String ffmpegCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfmpeg() : ffmpeg;
    }

    private String ffprobeCommand() {
        return binaryResolver != null ? binaryResolver.resolveFfprobe() : ffprobe;
    }

    private void markProcessing(Material material, int attempt) {
        material.setStatus(STATUS_PROCESSING);
        material.setPreprocessError(null);
        material.setPreprocessAttempt(attempt);
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, material.getId())
                .set(Material::getStatus, STATUS_PROCESSING)
                .set(Material::getPreprocessError, null)
                .set(Material::getPreprocessAttempt, attempt));
    }

    private void markStage(Long materialId, String stage) {
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getPreprocessStage, stage));
    }

    private void markReady(Material material) {
        materialMapper.update(null, updateCurrentMaterial(material)
                .set(Material::getStatus, STATUS_READY)
                .set(Material::getPreprocessStage, STAGE_DONE)
                .set(Material::getPreprocessError, null)
                .set(Material::getPreprocessAttempt, 0));
    }

    private LambdaUpdateWrapper<Material> updateCurrentMaterial(Material material) {
        // 正在处理的文件可能被替换，完成状态须匹配原上传对象。
        return Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, material.getId())
                .eq(material.getObjectKey() != null, Material::getObjectKey, material.getObjectKey());
    }

    private void markFailed(Long materialId, RuntimeException exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            message = "预处理失败";
        }
        materialMapper.update(null, failedUpdate(materialId, message));
    }

    static LambdaUpdateWrapper<Material> enqueueFailureUpdate(Long materialId) {
        return failedUpdate(materialId, "预处理入队失败，请重试")
                .eq(Material::getStatus, STATUS_PROCESSING)
                .eq(Material::getPreprocessAttempt, 0);
    }

    private static LambdaUpdateWrapper<Material> failedUpdate(Long materialId, String message) {
        if (message.codePointCount(0, message.length()) > MAX_ERROR_LENGTH) {
            message = message.substring(0, message.offsetByCodePoints(0, MAX_ERROR_LENGTH));
        }
        return Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getStatus, STATUS_FAILED)
                .set(Material::getPreprocessError, message);
    }

    String run(List<String> command) {
        Path stdout = null;
        Path stderr = null;
        Process process = null;
        try {
            stdout = Files.createTempFile("sujistudy-preprocess-", ".stdout");
            stderr = Files.createTempFile("sujistudy-preprocess-", ".stderr");
            process = new ProcessBuilder(command)
                    .redirectOutput(stdout.toFile())
                    .redirectError(stderr.toFile())
                    .start();
            process.getOutputStream().close();
            int status = process.waitFor();
            if (status != 0) {
                String message = Files.readString(stderr, StandardCharsets.UTF_8).strip();
                throw new IllegalStateException(command.get(0) + " 退出码 " + status + "："
                        + (message.isEmpty() ? "没有输出" : summarize(message)));
            }
            return Files.readString(stdout, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("执行 " + command.get(0) + " 失败：" + exception.getMessage(), exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(command.get(0) + " 执行中断", exception);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            deleteQuietly(stdout);
            deleteQuietly(stderr);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // 临时文件会在系统清理时删除。
            }
        }
    }

    private static String summarize(String output) {
        return output.length() <= 1000 ? output : output.substring(output.length() - 1000);
    }

    private record VideoProbe(boolean mp4, boolean h264, boolean audioCompatible, boolean hasAudio) {
    }
}
