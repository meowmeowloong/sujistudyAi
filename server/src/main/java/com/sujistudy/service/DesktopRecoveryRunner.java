package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@Profile("desktop")
public class DesktopRecoveryRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(DesktopRecoveryRunner.class);
    private static final String MATERIAL_INTERRUPTED = "上次预处理中断，请重试";
    private static final String MATERIAL_UNFINISHED = "上次预处理未完成，请重试";
    private static final String MATERIAL_ENQUEUE_FAILED = "预处理恢复入队失败，请重试";
    private static final int MAX_ERROR_LENGTH = 500;

    private final MaterialMapper materialMapper;
    private final HarnessRunMapper harnessRunMapper;
    private final TaskQueueGateway taskQueueGateway;
    private final MaterialPreprocessService preprocessService;
    private final QuotaService quotaService;
    private final AtomicBoolean recovered = new AtomicBoolean();

    @Autowired
    public DesktopRecoveryRunner(MaterialMapper materialMapper, HarnessRunMapper harnessRunMapper,
                                 TaskQueueGateway taskQueueGateway, MaterialPreprocessService preprocessService,
                                 QuotaService quotaService) {
        this.materialMapper = materialMapper;
        this.harnessRunMapper = harnessRunMapper;
        this.taskQueueGateway = taskQueueGateway;
        this.preprocessService = preprocessService;
        this.quotaService = quotaService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (recovered.compareAndSet(false, true)) {
            recover();
        }
    }

    public int recover() {
        int recoveredCount = 0;
        List<Material> processing = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .eq(Material::getStatus, MaterialPreprocessService.STATUS_PROCESSING));
        for (Material material : processing) {
            if (material == null || material.getId() == null) {
                continue;
            }
            int attempts = material.getPreprocessAttempt() == null ? 0 : material.getPreprocessAttempt();
            if (attempts >= preprocessService.maxAttempts()) {
                markMaterialFailed(material.getId(), MATERIAL_INTERRUPTED);
                continue;
            }
            try {
                taskQueueGateway.enqueuePreprocess(material.getId());
                recoveredCount++;
            } catch (RuntimeException exception) {
                LOGGER.warn("恢复材料 {} 的预处理任务入队失败", material.getId(), exception);
                markMaterialFailed(material.getId(), MATERIAL_ENQUEUE_FAILED);
            }
        }
        // 旧版本导入本地视频时会先写 READY 再入队，重启后尚未开始的条目会停在 READY 且无阶段。
        List<Material> unfinishedLocalVideos = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .eq(Material::getStatus, MaterialPreprocessService.STATUS_READY)
                .eq(Material::getMaterialType, MaterialType.VIDEO)
                .isNull(Material::getPreprocessStage)
                .isNotNull(Material::getLocalSourcePath));
        for (Material material : unfinishedLocalVideos) {
            if (material == null || material.getId() == null) {
                continue;
            }
            markMaterialFailed(material.getId(), MATERIAL_UNFINISHED);
        }
        List<HarnessRun> runs = harnessRunMapper.selectList(Wrappers.<HarnessRun>lambdaQuery()
                .in(HarnessRun::getStatus, List.of("PENDING", "RUNNING")));
        for (HarnessRun run : runs) {
            if (run == null || run.getRunId() == null || run.getRunId().isBlank()) {
                continue;
            }
            int attempts = run.getAttempts() == null ? 0 : run.getAttempts();
            if (attempts >= preprocessService.maxAttempts()) {
                markRunFailed(run);
                continue;
            }
            try {
                boolean ownKeyRequired = quotaService != null && quotaService.requiresOwnKey(run.getUserId());
                taskQueueGateway.enqueueHarness(new RunMessage(run.getRunId(), ownKeyRequired));
                recoveredCount++;
            } catch (RuntimeException exception) {
                LOGGER.warn("恢复编排任务 {} 入队失败", run.getRunId(), exception);
                markRunFailed(run);
            }
        }
        if (recoveredCount > 0 || !processing.isEmpty() || !unfinishedLocalVideos.isEmpty() || !runs.isEmpty()) {
            LOGGER.info("桌面启动恢复完成：重新投递 {} 个任务，扫描中断材料 {} 个、未完成本地视频 {} 个、编排 {} 个",
                    recoveredCount, processing.size(), unfinishedLocalVideos.size(), runs.size());
        }
        return recoveredCount;
    }

    private void markMaterialFailed(Long materialId, String message) {
        String error = message == null ? MATERIAL_INTERRUPTED : message;
        if (error.codePointCount(0, error.length()) > MAX_ERROR_LENGTH) {
            error = error.substring(0, error.offsetByCodePoints(0, MAX_ERROR_LENGTH));
        }
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getStatus, MaterialPreprocessService.STATUS_FAILED)
                .set(Material::getPreprocessError, error));
    }

    private void markRunFailed(HarnessRun run) {
        harnessRunMapper.update(null, Wrappers.<HarnessRun>lambdaUpdate()
                .eq(HarnessRun::getRunId, run.getRunId())
                .set(HarnessRun::getStatus, "FAILED")
                .set(HarnessRun::getFinishedAt, LocalDateTime.now()));
    }
}
