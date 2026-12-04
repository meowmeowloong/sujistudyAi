package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.service.ExtractionService;
import com.sujistudy.service.ExtractionService.ExtractionResult;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.FrameOcrService;
import com.sujistudy.service.FrameOcrService.FrameOcrResult;
import com.sujistudy.service.MaterialPreprocessService;
import com.sujistudy.service.OperationGuardService;
import com.sujistudy.service.OperationGuardService.LimitExceededException;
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

    public MaterialController(MaterialService materialService, ExtractionService extractionService) {
        this(materialService, extractionService, null, null, null);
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

    @Autowired
    public MaterialController(MaterialService materialService, ExtractionService extractionService,
                              VideoTranscriptionService transcriptionService, FrameOcrService frameOcrService,
                              MaterialPreprocessService preprocessService, OperationGuardService guard) {
        this.materialService = materialService;
        this.extractionService = extractionService;
        this.transcriptionService = transcriptionService;
        this.frameOcrService = frameOcrService;
        this.preprocessService = preprocessService;
        this.guard = guard;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Material create(@RequestBody CreateMaterialRequest request) {
        return materialService.create(request.type(), request.title(), UserContext.require());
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

    public record CreateMaterialRequest(String type, String title) {
    }
}
