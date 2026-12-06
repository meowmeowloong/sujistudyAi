package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackContrastEvidence;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.ExaminerAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.harness.QuickRefBuilder.Candidate;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.supplement.SupplementView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class PackService {

    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;
    private final PackEvidenceMapper packEvidenceMapper;
    private final EvidenceValidator evidenceValidator;
    private final PackQuickRefMapper packQuickRefMapper;
    private final PackContrastMapper packContrastMapper;
    private final PackContrastEvidenceMapper packContrastEvidenceMapper;
    private final PointSupplementMapper pointSupplementMapper;
    private final PackCache cache;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public PackService(PackMapper packMapper, PackPointMapper packPointMapper,
                       PackEvidenceMapper packEvidenceMapper, EvidenceValidator evidenceValidator,
                       PackQuickRefMapper packQuickRefMapper, PackContrastMapper packContrastMapper,
                       PackContrastEvidenceMapper packContrastEvidenceMapper, PointSupplementMapper pointSupplementMapper,
                       PackCache cache) {
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
        this.packEvidenceMapper = packEvidenceMapper;
        this.evidenceValidator = evidenceValidator;
        this.packQuickRefMapper = packQuickRefMapper;
        this.packContrastMapper = packContrastMapper;
        this.packContrastEvidenceMapper = packContrastEvidenceMapper;
        this.pointSupplementMapper = pointSupplementMapper;
        this.cache = cache;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public void persist(String runId, HarnessContext ctx) {
        Pack old = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (old != null) {
            for (PackPoint point : packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                    .eq(PackPoint::getPackId, old.getId()))) {
                packEvidenceMapper.delete(Wrappers.<PackEvidence>lambdaQuery()
                        .eq(PackEvidence::getPointId, point.getId()));
            }
            packPointMapper.delete(Wrappers.<PackPoint>lambdaQuery().eq(PackPoint::getPackId, old.getId()));
            deleteSupplementaryRows(old.getId());
            packMapper.deleteById(old.getId());
        }

        List<Map<String, String>> outline = (List<Map<String, String>>) ctx.getState("outline");
        List<ClaimBatch> batches = (List<ClaimBatch>) ctx.getState("batches");
        Pack pack = new Pack();
        pack.setRunId(runId);
        pack.setTitle("复习笔记 " + runId.substring(0, Math.min(8, runId.length())));
        pack.setStatus("DONE");
        pack.setStructureJson(buildStructure(outline == null ? List.of() : outline));
        packMapper.insert(pack);

        int order = 0;
        for (ClaimBatch batch : batches == null ? List.<ClaimBatch>of() : batches) {
            String status = "INVALID".equals(batch.status()) || "PENDING_CONFIRM".equals(batch.status())
                    ? "PENDING_CONFIRM" : "DONE";
            for (NoteClaim claim : batch.claims()) {
                if (claim.evidence() == null || claim.evidence().isEmpty()) {
                    continue;
                }
                List<PackEvidence> evidences = new ArrayList<>();
                int invalidEvidenceCount = 0;
                for (Map<String, String> item : claim.evidence()) {
                    EvidenceValidator.Validation check =
                            evidenceValidator.validate(item.get("evType"), item.get("locatorJson"));
                    PackEvidence evidence = new PackEvidence();
                    evidence.setEvType(item.get("evType"));
                    evidence.setLocatorJson(item.get("locatorJson"));
                    evidence.setSnippet(item.get("snippet"));
                    evidence.setStatus(check.valid() ? "DONE" : "PENDING_CONFIRM");
                    evidence.setReason(check.valid() ? null : check.reason());
                    if (!check.valid()) {
                        invalidEvidenceCount++;
                    }
                    evidences.add(evidence);
                }

                PackPoint point = new PackPoint();
                point.setPackId(pack.getId());
                point.setSection(claim.section());
                point.setPointName(claim.point());
                point.setConclusion(claim.conclusion());
                point.setStatus(invalidEvidenceCount > 0 ? "PENDING_CONFIRM" : status);
                point.setOrderIndex(order++);
                packPointMapper.insert(point);

                for (PackEvidence evidence : evidences) {
                    evidence.setPointId(point.getId());
                    packEvidenceMapper.insert(evidence);
                }
            }
        }
        persistSupplementaryRows(pack.getId(), (List<Candidate>) ctx.getState("quickRefs"),
                (List<ExaminerAgent.Contrast>) ctx.getState("contrasts"));
        cache.invalidateAfterCommit(runId);
    }

    private void deleteSupplementaryRows(Long packId) {
        packQuickRefMapper.delete(Wrappers.<PackQuickRef>lambdaQuery().eq(PackQuickRef::getPackId, packId));
        for (PackContrast contrast : packContrastMapper.selectList(Wrappers.<PackContrast>lambdaQuery()
                .eq(PackContrast::getPackId, packId))) {
            packContrastEvidenceMapper.delete(Wrappers.<PackContrastEvidence>lambdaQuery()
                    .eq(PackContrastEvidence::getContrastId, contrast.getId()));
        }
        packContrastMapper.delete(Wrappers.<PackContrast>lambdaQuery().eq(PackContrast::getPackId, packId));
    }

    private void persistSupplementaryRows(Long packId, List<Candidate> quickRefs,
                                          List<ExaminerAgent.Contrast> contrasts) {
        int order = 0;
        for (Candidate ref : quickRefs == null ? List.<Candidate>of() : quickRefs) {
            PackQuickRef row = new PackQuickRef();
            row.setPackId(packId);
            row.setContent(ref.content());
            row.setEvType(ref.evType());
            row.setLocatorJson(ref.locatorJson());
            row.setOrderIndex(order++);
            packQuickRefMapper.insert(row);
        }

        order = 0;
        for (ExaminerAgent.Contrast contrast : contrasts == null ? List.<ExaminerAgent.Contrast>of() : contrasts) {
            PackContrast row = new PackContrast();
            row.setPackId(packId);
            row.setTitle(contrast.title());
            row.setLeftName(contrast.leftName());
            row.setLeftDesc(contrast.leftDesc());
            row.setRightName(contrast.rightName());
            row.setRightDesc(contrast.rightDesc());
            row.setOrderIndex(order++);
            packContrastMapper.insert(row);
            insertContrastEvidence(row.getId(), "L", contrast.leftEvidence());
            insertContrastEvidence(row.getId(), "R", contrast.rightEvidence());
        }
    }

    private void insertContrastEvidence(Long contrastId, String side, List<Map<String, String>> items) {
        for (Map<String, String> item : items) {
            EvidenceValidator.Validation check = evidenceValidator.validate(item.get("evType"), item.get("locatorJson"));
            PackContrastEvidence evidence = new PackContrastEvidence();
            evidence.setContrastId(contrastId);
            evidence.setSide(side);
            evidence.setEvType(item.get("evType"));
            evidence.setLocatorJson(item.get("locatorJson"));
            evidence.setSnippet(item.get("snippet"));
            evidence.setStatus(check.valid() ? "DONE" : "PENDING_CONFIRM");
            evidence.setReason(check.valid() ? null : check.reason());
            packContrastEvidenceMapper.insert(evidence);
        }
    }

    private String buildStructure(List<Map<String, String>> outline) {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (Map<String, String> item : outline) {
            grouped.computeIfAbsent(item.get("section"), section -> new ArrayList<>()).add(item.get("point"));
        }
        List<Map<String, Object>> structure = new ArrayList<>();
        grouped.forEach((section, points) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("section", section);
            entry.put("points", points);
            structure.add(entry);
        });
        try {
            return objectMapper.writeValueAsString(structure);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<NoteSummary> listNotes(Long userId) {
        List<Pack> packs = packMapper.selectList(Wrappers.<Pack>lambdaQuery()
                .select(Pack::getId, Pack::getRunId, Pack::getTitle, Pack::getCreatedAt)
                .apply("run_id IN (SELECT run_id FROM harness_run WHERE user_id = {0})", userId)
                .orderByDesc(Pack::getCreatedAt, Pack::getId)
                .last("LIMIT 50"));
        if (packs.isEmpty()) {
            return List.of();
        }

        List<Long> packIds = packs.stream().map(Pack::getId).toList();
        List<Map<String, Object>> counts = packPointMapper.selectMaps(Wrappers.<PackPoint>query()
                .select("pack_id", "COUNT(*) AS point_count")
                .in("pack_id", packIds)
                .groupBy("pack_id"));
        Map<Long, Long> pointCounts = new HashMap<>();
        for (Map<String, Object> row : counts) {
            long packId = ((Number) row.get("pack_id")).longValue();
            long pointCount = ((Number) row.get("point_count")).longValue();
            pointCounts.put(packId, pointCount);
        }
        return packs.stream()
                .map(pack -> new NoteSummary(pack.getRunId(), pack.getTitle(),
                        pack.getCreatedAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                        pointCounts.getOrDefault(pack.getId(), 0L)))
                .toList();
    }

    public PackView getPack(String runId) {
        PackView cached = cache.get(runId);
        if (cached != null) {
            return cached;
        }
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery().eq(Pack::getRunId, runId));
        if (pack == null) {
            throw new ExtractionService.MaterialNotFoundException("复习笔记不存在");
        }
        List<PackPointView> views = new ArrayList<>();
        for (PackPoint point : packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, pack.getId())
                .orderByAsc(PackPoint::getOrderIndex)
                .orderByAsc(PackPoint::getId))) {
            List<PackEvidence> evidences = packEvidenceMapper.selectList(Wrappers.<PackEvidence>lambdaQuery()
                    .eq(PackEvidence::getPointId, point.getId())
                    .orderByAsc(PackEvidence::getId));
            views.add(new PackPointView(point, evidences));
        }
        List<PackQuickRef> quickRefs = packQuickRefMapper.selectList(Wrappers.<PackQuickRef>lambdaQuery()
                .eq(PackQuickRef::getPackId, pack.getId())
                .orderByAsc(PackQuickRef::getOrderIndex)
                .orderByAsc(PackQuickRef::getId));
        List<ContrastView> contrasts = new ArrayList<>();
        for (PackContrast contrast : packContrastMapper.selectList(Wrappers.<PackContrast>lambdaQuery()
                .eq(PackContrast::getPackId, pack.getId())
                .orderByAsc(PackContrast::getOrderIndex)
                .orderByAsc(PackContrast::getId))) {
            List<PackContrastEvidence> evidence = packContrastEvidenceMapper.selectList(
                    Wrappers.<PackContrastEvidence>lambdaQuery()
                            .eq(PackContrastEvidence::getContrastId, contrast.getId())
                            .orderByAsc(PackContrastEvidence::getId));
            contrasts.add(new ContrastView(contrast.getId(), contrast.getTitle(), contrast.getLeftName(),
                    contrast.getLeftDesc(), contrast.getRightName(), contrast.getRightDesc(),
                    evidence.stream().filter(item -> "L".equals(item.getSide())).toList(),
                    evidence.stream().filter(item -> "R".equals(item.getSide())).toList()));
        }
        List<SupplementView> supplements = pointSupplementMapper.selectList(Wrappers.<PointSupplement>lambdaQuery()
                .eq(PointSupplement::getRunId, runId).orderByAsc(PointSupplement::getId))
                .stream().map(row -> SupplementView.from(row, objectMapper)).toList();
        PackView view = new PackView(pack, views, quickRefs, contrasts, supplements);
        cache.put(view);
        return view;
    }

    public record NoteSummary(String runId, String title, String updatedAt, long pointCount) {}

    public record PackView(Pack pack, List<PackPointView> points,
                           List<PackQuickRef> quickRefs, List<ContrastView> contrasts,
                           List<SupplementView> supplements) {}

    public record PackPointView(PackPoint point, List<PackEvidence> evidences) {}

    public record ContrastView(Long id, String title, String leftName, String leftDesc,
                               String rightName, String rightDesc, List<PackContrastEvidence> leftEvidence,
                               List<PackContrastEvidence> rightEvidence) {}
}
