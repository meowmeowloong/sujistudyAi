package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.harness.RunView;
import com.sujistudy.harness.StartResult;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExamFrequencyService;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.FlashcardProgressService;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperGenerationJobService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import com.sujistudy.service.SamplePackService;
import com.sujistudy.service.StudyProgressService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@RestController
@RequestMapping("/api/harness")
public class HarnessController {

    private final HarnessOrchestrator orchestrator;
    private final PackService packService;
    private final PaperService paperService;
    private final QuotaService quota;
    private final ChatModelFactory models;
    private final RedisLock redisLock;
    private final PaperGenerationJobService paperJobs;
    private MaterialService materialService;
    private ExamFrequencyService examFrequencyService;
    private StudyProgressService studyProgressService;
    private FlashcardProgressService flashcardProgressService;
    private SamplePackService samplePackService;
    private com.sujistudy.harness.PlannerAgent plannerAgent;

    public HarnessController(HarnessOrchestrator orchestrator, PackService packService, PaperService paperService,
                             QuotaService quota, ChatModelFactory models, RedisLock redisLock,
                             PaperGenerationJobService paperJobs) {
        this(orchestrator, packService, paperService, quota, models, redisLock, paperJobs, null, null);
    }

    @Autowired
    public HarnessController(HarnessOrchestrator orchestrator, PackService packService, PaperService paperService,
                             QuotaService quota, ChatModelFactory models, RedisLock redisLock,
                             PaperGenerationJobService paperJobs,
                             @Nullable MaterialService materialService,
                             @Nullable ExamFrequencyService examFrequencyService) {
        this.orchestrator = orchestrator;
        this.packService = packService;
        this.paperService = paperService;
        this.quota = quota;
        this.models = models;
        this.redisLock = redisLock;
        this.paperJobs = paperJobs;
        this.materialService = materialService;
        this.examFrequencyService = examFrequencyService;
    }

    public void setExamFrequencyService(ExamFrequencyService examFrequencyService) {
        this.examFrequencyService = examFrequencyService;
    }

    public void setMaterialService(MaterialService materialService) {
        this.materialService = materialService;
    }

    @Autowired(required = false)
    public void setStudyProgressService(StudyProgressService studyProgressService) {
        this.studyProgressService = studyProgressService;
    }

    @Autowired(required = false)
    public void setFlashcardProgressService(FlashcardProgressService flashcardProgressService) {
        this.flashcardProgressService = flashcardProgressService;
    }

    @Autowired(required = false)
    public void setSamplePackService(SamplePackService samplePackService) {
        this.samplePackService = samplePackService;
    }

    @Autowired(required = false)
    public void setPlannerAgent(com.sujistudy.harness.PlannerAgent plannerAgent) {
        this.plannerAgent = plannerAgent;
    }

    @PostMapping("/sample")
    public PackService.NoteSummary loadSamplePack() {
        if (samplePackService == null) {
            throw new IllegalStateException("示例课程包服务不可用");
        }
        return samplePackService.ensureSamplePack(UserContext.require());
    }

    @PostMapping("/runs")
    public StartResult start(@RequestBody StartRunRequest request) {
        return orchestrator.enqueue(request.materialIds(), request.forceFailBatch(), request.forceFailRole(),
                UserContext.require());
    }

    @GetMapping("/runs")
    public List<PackService.NoteSummary> listNotes() {
        return packService.listNotes(UserContext.require());
    }

    @GetMapping("/runs/{runId}")
    public RunView getRun(@PathVariable("runId") String runId) {
        return orchestrator.getRun(runId, UserContext.require());
    }

    @GetMapping("/runs/{runId}/pack")
    public PackService.PackView getPack(@PathVariable("runId") String runId) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        return packService.getPack(run.getRunId(), userId);
    }

    @GetMapping("/runs/{runId}/progress")
    public StudyProgressService.StudyProgressView getProgress(@PathVariable("runId") String runId) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (studyProgressService == null) {
            return new StudyProgressService.StudyProgressView(run.getRunId(), List.of());
        }
        return studyProgressService.getProgress(run.getRunId(), userId);
    }

    @PutMapping("/runs/{runId}/points/{pointId}/mastery")
    public StudyProgressService.PointMasteryResult setPointMastery(
            @PathVariable("runId") String runId,
            @PathVariable("pointId") Long pointId,
            @RequestBody(required = false) PointMasteryRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (request == null || request.mastered() == null) {
            throw new IllegalArgumentException("请指定掌握状态");
        }
        if (studyProgressService == null) {
            throw new IllegalStateException("学习进度服务不可用");
        }
        return studyProgressService.setPointMastery(run.getRunId(), pointId, userId, request.mastered());
    }

    @GetMapping("/runs/{runId}/flashcards/progress")
    public FlashcardProgressService.FlashcardProgressList getFlashcardProgress(
            @PathVariable("runId") String runId) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (flashcardProgressService == null) {
            throw new IllegalStateException("闪卡进度服务不可用");
        }
        return flashcardProgressService.list(run.getRunId(), userId);
    }

    @PutMapping("/runs/{runId}/flashcards/progress")
    public FlashcardProgressService.FlashcardSaveResult saveFlashcardProgress(
            @PathVariable("runId") String runId,
            @RequestBody(required = false) SaveFlashcardRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (request == null) {
            throw new IllegalArgumentException("请提供闪卡进度");
        }
        if (flashcardProgressService == null) {
            throw new IllegalStateException("闪卡进度服务不可用");
        }
        return flashcardProgressService.save(run.getRunId(), userId, request.cardKey(), request.intervalTag());
    }

    @PostMapping("/runs/{runId}/papers/{paperId}/questions/{questionNo}/variant")
    public PaperService.VariantQuestionView generateVariant(
            @PathVariable("runId") String runId,
            @PathVariable("paperId") Long paperId,
            @PathVariable("questionNo") Integer questionNo,
            @RequestBody(required = false) VariantRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        List<String> previousStems = request == null || request.previousStems() == null
                ? List.of() : request.previousStems();
        if (samplePackService != null && SamplePackService.isSampleRun(run.getRunId())) {
            return paperService.generateVariant(run.getRunId(), paperId, questionNo, previousStems);
        }
        boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
        return models.withCurrent(ownKeyRequired,
                () -> paperService.generateVariant(run.getRunId(), paperId, questionNo, previousStems));
    }

    @PostMapping("/runs/{runId}/papers")
    public PaperService.PaperPair generatePapers(@PathVariable("runId") String runId,
                                                 @RequestBody PaperRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        String storedRunId = run.getRunId();
        var lease = redisLock.tryAcquire(storedRunId).orElseThrow(PaperGenerationBusyException::new);
        try (lease) {
            boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
            return models.withCurrent(ownKeyRequired, () -> paperService.generate(storedRunId, request.description()));
        }
    }

    @GetMapping("/runs/{runId}/papers")
    public PaperService.PaperPair getPapers(@PathVariable("runId") String runId) {
        orchestrator.requireOwnedRun(runId, UserContext.require());
        return paperService.latest(runId);
    }

    @GetMapping("/runs/{runId}/papers/{paperId}")
    public PaperService.PaperPair getPaper(@PathVariable("runId") String runId,
                                          @PathVariable("paperId") Long paperId) {
        var run = orchestrator.requireOwnedRun(runId, UserContext.require());
        return paperService.get(run.getRunId(), paperId);
    }

    @PostMapping("/runs/{runId}/papers/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PaperGenerationJobService.StartResult startPaperGeneration(@PathVariable("runId") String runId,
                                                                      @RequestBody PaperRequest request) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        boolean ownKeyRequired = quota.admit(userId).ownKeyRequired();
        return paperJobs.start(run.getRunId(), userId, ownKeyRequired, request.description());
    }

    @GetMapping("/runs/{runId}/papers/jobs/{jobId}")
    public PaperGenerationJobService.JobView getPaperGeneration(@PathVariable("runId") String runId,
                                                                 @PathVariable("jobId") String jobId) {
        Long userId = UserContext.require();
        var run = orchestrator.requireOwnedRun(runId, userId);
        return paperJobs.get(run.getRunId(), userId, jobId);
    }

    @PostMapping("/runs/{runId}/reorganize")
    public PackService.PackView reorganizePack(@PathVariable("runId") String runId) {
        Long userId = UserContext.require();
        HarnessRun run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        if (plannerAgent == null) {
            throw new IllegalStateException("目录整理服务不可用");
        }
        // 大模型归并调用放在事务外，避免桌面端 SQLite 单连接被占满。
        var items = packService.listReorganizeItems(run.getRunId());
        QuotaService.Admission admission = quota.admit(userId);
        var reorganized = models.withCurrent(admission.ownKeyRequired(),
                () -> plannerAgent.reorganizeIndexedPoints(items));
        packService.applyReorganizedPoints(run.getRunId(), reorganized);
        return packService.getPack(run.getRunId(), userId);
    }

    @PostMapping("/runs/{runId}/exam-frequency/refresh")
    public PackService.PackView refreshExamFrequency(
            @PathVariable("runId") String runId,
            @RequestBody(required = false) ExamFrequencyRefreshRequest request) {
        Long userId = UserContext.require();
        HarnessRun run = orchestrator.requireOwnedRun(runId, userId);
        if (!"DONE".equals(run.getStatus())) {
            throw new IllegalArgumentException("尚未生成复习笔记");
        }
        if (examFrequencyService == null) {
            throw new IllegalStateException("考频服务不可用");
        }
        List<Long> mergedMaterialIds = mergeMaterialIds(run, request, userId);
        QuotaService.Admission admission = quota.admit(userId);
        models.withCurrent(admission.ownKeyRequired(), () -> {
            examFrequencyService.recalculate(run.getRunId(), mergedMaterialIds);
            return null;
        });
        orchestrator.updateMaterialIds(run, mergedMaterialIds);
        packService.invalidateCache(run.getRunId());
        return packService.getPack(run.getRunId());
    }

    private List<Long> mergeMaterialIds(HarnessRun run, ExamFrequencyRefreshRequest request, Long userId) {
        LinkedHashSet<Long> merged = new LinkedHashSet<>(parseMaterialIds(run.getMaterialIds()));
        List<Long> additions = request == null || request.materialIds() == null
                ? List.of() : request.materialIds();
        for (Long materialId : additions) {
            if (materialId == null) {
                throw new IllegalArgumentException("材料编号无效");
            }
            if (merged.contains(materialId)) {
                continue;
            }
            validateReadyOwnedMaterial(materialId, userId);
            merged.add(materialId);
        }
        return new ArrayList<>(merged);
    }

    private void validateReadyOwnedMaterial(Long materialId, Long userId) {
        Material material = materialService == null
                ? orchestrator.requireOwnedReadyMaterial(materialId, userId)
                : materialService.requireOwned(materialId, userId);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在");
        }
        if (!"READY".equals(material.getStatus())) {
            throw new IllegalArgumentException("材料未完成预处理，请等待或重试");
        }
    }

    private static List<Long> parseMaterialIds(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .map(Long::valueOf)
                .toList();
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> runNotFound(MaterialNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(PaperGenerationBusyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> generationBusy(PaperGenerationBusyException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", Objects.toString(exception.getMessage(), ""));
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Map<String, String> illegalState(IllegalStateException exception) {
        return Map.of("error", Objects.toString(exception.getMessage(), ""));
    }

    public record StartRunRequest(List<Long> materialIds, boolean forceFailBatch, String forceFailRole) {}

    public record PaperRequest(String description) {}

    public record ExamFrequencyRefreshRequest(List<Long> materialIds) {}

    public record PointMasteryRequest(Boolean mastered) {}

    public record SaveFlashcardRequest(String cardKey, String intervalTag) {}

    public record VariantRequest(List<String> previousStems) {}
}
