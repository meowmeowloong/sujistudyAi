package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.PageRangeParser;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService;
import com.sujistudy.service.ExtractionService.ExtractionResult;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.FrameOcrService;
import com.sujistudy.service.FrameOcrService.FrameOcrResult;
import com.sujistudy.service.LocalVideoImportService;
import com.sujistudy.service.MaterialAssetOcrService;
import com.sujistudy.service.MaterialAssetOcrService.AssetOcrResult;
import com.sujistudy.service.MaterialPreprocessService;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.OperationGuardService.LimitExceededException;
import com.sujistudy.service.QuotaExhaustedException;
import com.sujistudy.service.QuotaService;
import com.sujistudy.service.VideoTranscriptionService;
import com.sujistudy.service.VideoTranscriptionService.TranscriptionResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/materials")
public class MaterialController {

    private final MaterialService materialService;
    private final ExtractionService extractionService;
    private final VideoTranscriptionService transcriptionService;
    private final FrameOcrService frameOcrService;
    private final MaterialPreprocessService preprocessService;
    private final OperationGuardService guard;
    private QuotaService quotaService;
    private ChatModelFactory chatModelFactory;
    private LocalVideoImportService localVideoImportService;
    private MaterialAssetOcrService materialAssetOcrService;

    public MaterialController(MaterialService materialService, ExtractionService extractionService) {
        this(materialService, extractionService, (VideoTranscriptionService) null, (FrameOcrService) null,
                (MaterialPreprocessService) null);
    }

    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService) {
        this(materialService, extractionService, transcriptionService, null, null);
    }

    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                              MaterialPreprocessService preprocessService) {
        this(materialService, extractionService, transcriptionService, frameOcrService, preprocessService,
                OperationGuardService.withoutRedis());
    }

    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                              MaterialPreprocessService preprocessService, QuotaService quotaService,
                              ChatModelFactory chatModelFactory) {
        this(materialService, extractionService, transcriptionService, frameOcrService, preprocessService,
                OperationGuardService.withoutRedis(), quotaService, chatModelFactory);
    }

    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              MaterialPreprocessService preprocessService, QuotaService quotaService,
                              ChatModelFactory chatModelFactory) {
        this(materialService, extractionService, null, null, preprocessService,
                OperationGuardService.withoutRedis(), quotaService, chatModelFactory);
    }

    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                              MaterialPreprocessService preprocessService, OperationGuardService guard) {
        this(materialService, extractionService, transcriptionService, frameOcrService, preprocessService, guard,
                null, null);
    }

    @Autowired
    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                              MaterialPreprocessService preprocessService, OperationGuardService guard,
                              QuotaService quotaService, ChatModelFactory chatModelFactory) {
        this.materialService = materialService;
        this.extractionService = extractionService;
        this.transcriptionService = transcriptionService;
        this.frameOcrService = frameOcrService;
        this.preprocessService = preprocessService;
        this.guard = guard;
        this.quotaService = quotaService;
        this.chatModelFactory = chatModelFactory;
    }

    @Autowired(required = false)
    public void setQuotaService(QuotaService quotaService) {
        this.quotaService = quotaService;
    }

    @Autowired(required = false)
    public void setChatModelFactory(ChatModelFactory chatModelFactory) {
        this.chatModelFactory = chatModelFactory;
    }

    @Autowired(required = false)
    public void setMaterialAssetOcrService(MaterialAssetOcrService materialAssetOcrService) {
        this.materialAssetOcrService = materialAssetOcrService;
    }

    @Autowired(required = false)
    public void setLocalVideoImportService(LocalVideoImportService localVideoImportService) {
        this.localVideoImportService = localVideoImportService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Material create(@RequestBody CreateMaterialRequest request) {
        Long userId = UserContext.require();
        String normalizedSpec = PageRangeParser.normalizeAndValidateSyntax(request.ocrPagesSpec());
        if (normalizedSpec == null) {
            return materialService.create(request.type(), request.title(), userId);
        }
        return materialService.create(request.type(), request.title(), userId, normalizedSpec);
    }

    @PostMapping("/local-video")
    @ResponseStatus(HttpStatus.CREATED)
    public Material createLocalVideo(@RequestBody LocalVideoRequest request) {
        Long userId = UserContext.require();
        if (localVideoImportService == null) {
            throw new IllegalArgumentException("仅桌面版支持引用本地视频");
        }
        return localVideoImportService.importLocalVideo(request.path(), request.title(), userId);
    }

    @PostMapping("/local-file")
    @ResponseStatus(HttpStatus.CREATED)
    public Material createLocalFile(@RequestBody LocalFileRequest request) {
        Long userId = UserContext.require();
        if (localVideoImportService == null) {
            throw new IllegalArgumentException("仅桌面版支持免拷贝引用本地文件");
        }
        return localVideoImportService.importLocalFile(request.path(), request.type(), request.title(), userId);
    }

    @GetMapping
    public List<Material> list() {
        return materialService.list(UserContext.require());
    }

    @GetMapping("/{id}")
    public ResponseEntity<Material> getById(@PathVariable("id") Long id) {
        return ResponseEntity.of(materialService.findById(id, UserContext.require()));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable("id") Long id) {
        materialService.delete(id, UserContext.require());
    }

    @PostMapping("/{id}/extract")
    public ExtractionResult extract(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return extractionService.extract(id);
    }

    @PostMapping("/{id}/prepare")
    public Material prepare(@PathVariable("id") Long id) {
        Long userId = requireMaterialAction(id, "prepare");
        preprocessService.requeue(id);
        return materialService.requireOwned(id, userId);
    }

    @PostMapping("/{id}/ocr-pages")
    public OcrPagesResult ocrPages(@PathVariable("id") Long id, @RequestBody OcrPagesRequest request) {
        Long userId = UserContext.require();
        Material material = materialService.requireOwned(id, userId);
        MaterialType type = material.getMaterialType();
        if (type != MaterialType.LECTURE_PDF && type != MaterialType.PAST_EXAM
                && type != MaterialType.QUIZ && type != MaterialType.ASSIGNMENT) {
            throw new IllegalArgumentException("仅支持对 PDF 文档执行页码识别");
        }
        String status = material.getStatus();
        if ("PROCESSING".equals(status) || "CREATED".equals(status)) {
            throw new IllegalArgumentException("材料正在上传或处理中，请稍后再试");
        }
        String normalizedSpec = PageRangeParser.normalizeAndValidateSyntax(
                request == null ? null : request.pagesSpec());
        ExtractionService.PageOcrResult result;
        if (quotaService != null && chatModelFactory != null) {
            QuotaService.Admission admission = quotaService.admit(userId);
            result = chatModelFactory.withCurrent(admission.ownKeyRequired(),
                    () -> extractionService.ocrPages(id, normalizedSpec));
        } else {
            result = extractionService.ocrPages(id, normalizedSpec);
        }
        if (preprocessService != null) {
            preprocessService.refreshAfterOcr(id);
        }
        return new OcrPagesResult(result.material(), result.processedPages(), result.updatedBlocks());
    }

    @PostMapping("/{id}/assets/ocr")
    public AssetOcrResult ocrAssets(@PathVariable("id") Long id,
                                    @RequestBody(required = false) AssetOcrRequest request) {
        Long userId = UserContext.require();
        Material material = materialService.requireOwned(id, userId);
        if (material.getMaterialType() == MaterialType.VIDEO) {
            throw new IllegalArgumentException("不支持对视频材料识别资产图片");
        }
        String status = material.getStatus();
        if ("PROCESSING".equals(status) || "CREATED".equals(status)) {
            throw new IllegalArgumentException("材料正在上传或处理中，请稍后再试");
        }
        if (materialAssetOcrService == null) {
            throw new IllegalStateException("图片识别服务未启用");
        }
        Integer maxImages = request == null ? null : request.maxImages();
        String filename = request == null ? null : request.filename();
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        boolean retryFailed = request != null && Boolean.TRUE.equals(request.retryFailed());
        if (quotaService != null && chatModelFactory != null) {
            QuotaService.Admission admission = quotaService.admit(userId);
            return chatModelFactory.withCurrent(admission.ownKeyRequired(),
                    () -> materialAssetOcrService.recognizeAssets(id, maxImages, filename, force, retryFailed));
        }
        return materialAssetOcrService.recognizeAssets(id, maxImages, filename, force, retryFailed);
    }

    @GetMapping("/{id}/blocks")
    public List<MaterialBlock> listBlocks(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return extractionService.listBlocks(id);
    }

    @PostMapping("/{id}/transcribe")
    public TranscriptionResult transcribe(@PathVariable("id") Long id) {
        requireMaterialAction(id, "transcribe");
        return transcriptionService.transcribe(id);
    }

    @GetMapping("/{id}/segments")
    public List<VideoSegment> listSegments(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return transcriptionService.listSegments(id);
    }

    @PostMapping("/{id}/extract-frames")
    public FrameOcrResult extractFrames(@PathVariable("id") Long id) {
        requireMaterialAction(id, "extract-frames");
        return frameOcrService.extract(id);
    }

    @GetMapping("/{id}/frames")
    public List<VideoFrame> listFrames(@PathVariable("id") Long id) {
        materialService.requireOwned(id, UserContext.require());
        return frameOcrService.listFrames(id);
    }

    private Long requireMaterialAction(Long materialId, String action) {
        Long userId = UserContext.require();
        materialService.requireOwned(materialId, userId);
        guard.requireMaterialAction(userId, materialId, action);
        return userId;
    }

    @ExceptionHandler(LimitExceededException.class)
    public ResponseEntity<Map<String, String>> rateLimited(LimitExceededException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(QuotaExhaustedException.class)
    public ResponseEntity<Map<String, String>> quotaExhausted(QuotaExhaustedException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", exception.getMessage(), "code", "QUOTA_EXHAUSTED"));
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

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequestBody() {
        return Map.of("error", "请求体必须是有效的 JSON 对象");
    }

    public static class CreateMaterialRequest {
        private String type;
        private String title;
        private MaterialType materialType;
        private String fileName;
        private Long fileSize;
        private String ocrPagesSpec;

        public CreateMaterialRequest() {
        }

        public CreateMaterialRequest(String type, String title) {
            this.type = type;
            this.title = title;
        }

        public CreateMaterialRequest(String type, String title, String ocrPagesSpec) {
            this.type = type;
            this.title = title;
            this.ocrPagesSpec = ocrPagesSpec;
        }

        public CreateMaterialRequest(String title, MaterialType materialType, String fileName, Long fileSize) {
            this(title, materialType, fileName, fileSize, null);
        }

        public CreateMaterialRequest(String title, MaterialType materialType, String fileName, Long fileSize,
                                     String ocrPagesSpec) {
            this.title = title;
            this.materialType = materialType;
            this.fileName = fileName;
            this.fileSize = fileSize;
            this.ocrPagesSpec = ocrPagesSpec;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String type() {
            if (type != null && !type.isBlank()) {
                return type;
            }
            return materialType == null ? type : materialType.name();
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String title() {
            return title;
        }

        public MaterialType getMaterialType() {
            return materialType;
        }

        public void setMaterialType(MaterialType materialType) {
            this.materialType = materialType;
        }

        public MaterialType materialType() {
            return materialType;
        }

        public String getFileName() {
            return fileName;
        }

        public void setFileName(String fileName) {
            this.fileName = fileName;
        }

        public String fileName() {
            return fileName;
        }

        public Long getFileSize() {
            return fileSize;
        }

        public void setFileSize(Long fileSize) {
            this.fileSize = fileSize;
        }

        public Long fileSize() {
            return fileSize;
        }

        public String getOcrPagesSpec() {
            return ocrPagesSpec;
        }

        public void setOcrPagesSpec(String ocrPagesSpec) {
            this.ocrPagesSpec = ocrPagesSpec;
        }

        public String ocrPagesSpec() {
            return ocrPagesSpec;
        }
    }

    public record OcrPagesRequest(String pagesSpec) {
    }

    public record OcrPagesResult(Material material, List<Integer> processedPages, int updatedBlocks) {
    }

    public record LocalVideoRequest(String path, String title) {
    }

    public record LocalFileRequest(String path, String type, String title) {
    }

    public record AssetOcrRequest(Integer maxImages, String filename, Boolean force, Boolean retryFailed) {
    }
}
