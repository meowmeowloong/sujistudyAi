package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackContrastEvidence;
import com.sujistudy.entity.PackEmphasis;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.PointSupplement;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoEmphasisItem;
import com.sujistudy.harness.ClaimBatch;
import com.sujistudy.harness.ExaminerAgent;
import com.sujistudy.harness.HarnessContext;
import com.sujistudy.harness.NoteClaim;
import com.sujistudy.harness.QuickRefBuilder.Candidate;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEmphasisMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.mapper.VideoEmphasisItemMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import com.sujistudy.supplement.SupplementView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class PackService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PackService.class);

    private final PackMapper packMapper;
    private final PackPointMapper packPointMapper;
    private final PackEvidenceMapper packEvidenceMapper;
    private final EvidenceValidator evidenceValidator;
    private final PackQuickRefMapper packQuickRefMapper;
    private final PackContrastMapper packContrastMapper;
    private final PackContrastEvidenceMapper packContrastEvidenceMapper;
    private final PointSupplementMapper pointSupplementMapper;
    private final PackCache cache;
    private final PackEmphasisMapper packEmphasisMapper;
    private final VideoEmphasisMapper videoEmphasisMapper;
    private final VideoEmphasisItemMapper videoEmphasisItemMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExamFrequencyService examFrequencyService;
    private PackPointQuestionMapper packPointQuestionMapper;
    private StudyProgressService studyProgressService;
    private TransactionTemplate transactionTemplate;

    public PackService(PackMapper packMapper, PackPointMapper packPointMapper,
                       PackEvidenceMapper packEvidenceMapper, EvidenceValidator evidenceValidator,
                       PackQuickRefMapper packQuickRefMapper, PackContrastMapper packContrastMapper,
                       PackContrastEvidenceMapper packContrastEvidenceMapper, PointSupplementMapper pointSupplementMapper,
                       PackCache cache) {
        this(packMapper, packPointMapper, packEvidenceMapper, evidenceValidator, packQuickRefMapper,
                packContrastMapper, packContrastEvidenceMapper, pointSupplementMapper, cache,
                null, null, null);
    }

    @Autowired
    public PackService(PackMapper packMapper, PackPointMapper packPointMapper,
                       PackEvidenceMapper packEvidenceMapper, EvidenceValidator evidenceValidator,
                       PackQuickRefMapper packQuickRefMapper, PackContrastMapper packContrastMapper,
                       PackContrastEvidenceMapper packContrastEvidenceMapper, PointSupplementMapper pointSupplementMapper,
                       PackCache cache,
                       @Autowired(required = false) PackEmphasisMapper packEmphasisMapper,
                       @Autowired(required = false) VideoEmphasisMapper videoEmphasisMapper,
                       @Autowired(required = false) VideoEmphasisItemMapper videoEmphasisItemMapper) {
        this.packMapper = packMapper;
        this.packPointMapper = packPointMapper;
        this.packEvidenceMapper = packEvidenceMapper;
        this.evidenceValidator = evidenceValidator;
        this.packQuickRefMapper = packQuickRefMapper;
        this.packContrastMapper = packContrastMapper;
        this.packContrastEvidenceMapper = packContrastEvidenceMapper;
        this.pointSupplementMapper = pointSupplementMapper;
        this.cache = cache;
        this.packEmphasisMapper = packEmphasisMapper;
        this.videoEmphasisMapper = videoEmphasisMapper;
        this.videoEmphasisItemMapper = videoEmphasisItemMapper;
    }

    @Autowired(required = false)
    public void setExamFrequencyService(ExamFrequencyService examFrequencyService) {
        this.examFrequencyService = examFrequencyService;
    }

    @Autowired(required = false)
    public void setPackPointQuestionMapper(PackPointQuestionMapper packPointQuestionMapper) {
        this.packPointQuestionMapper = packPointQuestionMapper;
    }

    @Autowired(required = false)
    public void setStudyProgressService(StudyProgressService studyProgressService) {
        this.studyProgressService = studyProgressService;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    // 外部考频重算会调用大模型，必须在数据库事务外执行，避免桌面端 SQLite 单连接被长期占满导致 500。
    public void persist(String runId, HarnessContext ctx) {
        Long packId = transactionTemplate != null
                ? transactionTemplate.execute(status -> persistCore(runId, ctx))
                : persistCore(runId, ctx);
        if (examFrequencyService != null && packId != null) {
            try {
                examFrequencyService.recalculate(packId, ctx.materialIds());
            } catch (Exception exception) {
                LOGGER.warn("考点考频重算失败，保留已生成的复习笔记 runId={} packId={}",
                        runId, packId, exception);
            }
        }
        cache.invalidateAfterCommit(runId);
    }

    @SuppressWarnings("unchecked")
    private Long persistCore(String runId, HarnessContext ctx) {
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
        List<PackPoint> insertedPoints = new ArrayList<>();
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
                insertedPoints.add(point);

                for (PackEvidence evidence : evidences) {
                    evidence.setPointId(point.getId());
                    packEvidenceMapper.insert(evidence);
                }
            }
        }
        persistSupplementaryRows(pack.getId(), (List<Candidate>) ctx.getState("quickRefs"),
                (List<ExaminerAgent.Contrast>) ctx.getState("contrasts"));
        persistEmphasisRows(pack.getId(), insertedPoints, ctx.materialIds());
        return pack.getId();
    }

    private void deleteSupplementaryRows(Long packId) {
        packQuickRefMapper.delete(Wrappers.<PackQuickRef>lambdaQuery().eq(PackQuickRef::getPackId, packId));
        for (PackContrast contrast : packContrastMapper.selectList(Wrappers.<PackContrast>lambdaQuery()
                .eq(PackContrast::getPackId, packId))) {
            packContrastEvidenceMapper.delete(Wrappers.<PackContrastEvidence>lambdaQuery()
                    .eq(PackContrastEvidence::getContrastId, contrast.getId()));
        }
        packContrastMapper.delete(Wrappers.<PackContrast>lambdaQuery().eq(PackContrast::getPackId, packId));
        if (packEmphasisMapper != null) {
            packEmphasisMapper.delete(Wrappers.<PackEmphasis>lambdaQuery().eq(PackEmphasis::getPackId, packId));
        }
        if (packPointQuestionMapper != null) {
            packPointQuestionMapper.delete(Wrappers.<PackPointQuestion>lambdaQuery()
                    .eq(PackPointQuestion::getPackId, packId));
        }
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

    private void persistEmphasisRows(Long packId, List<PackPoint> points, List<Long> materialIds) {
        if (packEmphasisMapper == null || videoEmphasisMapper == null || videoEmphasisItemMapper == null
                || materialIds == null || materialIds.isEmpty()) {
            return;
        }
        List<Long> validMaterialIds = materialIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (validMaterialIds.isEmpty()) {
            return;
        }
        List<VideoEmphasis> emphases = videoEmphasisMapper.selectList(Wrappers.<VideoEmphasis>lambdaQuery()
                .in(VideoEmphasis::getMaterialId, validMaterialIds)
                .eq(VideoEmphasis::getStatus, "READY")
                .orderByAsc(VideoEmphasis::getId));
        if (emphases == null || emphases.isEmpty()) {
            return;
        }
        Map<Long, VideoEmphasis> byMaterial = new HashMap<>();
        for (VideoEmphasis emphasis : emphases) {
            if (emphasis != null && emphasis.getMaterialId() != null) {
                byMaterial.putIfAbsent(emphasis.getMaterialId(), emphasis);
            }
        }
        int order = 0;
        for (Long materialId : validMaterialIds) {
            VideoEmphasis emphasis = byMaterial.get(materialId);
            if (emphasis == null) {
                continue;
            }
            List<VideoEmphasisItem> items = videoEmphasisItemMapper.selectList(
                    Wrappers.<VideoEmphasisItem>lambdaQuery()
                            .eq(VideoEmphasisItem::getEmphasisId, emphasis.getId())
                            .orderByAsc(VideoEmphasisItem::getSeq)
                            .orderByAsc(VideoEmphasisItem::getId));
            if (items == null) {
                continue;
            }
            for (VideoEmphasisItem item : items) {
                if (item == null) {
                    continue;
                }
                PackEmphasis row = new PackEmphasis();
                row.setPackId(packId);
                row.setMaterialId(materialId);
                row.setPointId(bestPointId(points, item));
                row.setCategory(item.getCategory());
                row.setSummary(item.getSummary());
                row.setStartMs(item.getStartMs());
                row.setEndMs(item.getEndMs());
                row.setOrderIndex(order++);
                packEmphasisMapper.insert(row);
            }
        }
    }

    private static Long bestPointId(List<PackPoint> points, VideoEmphasisItem item) {
        Set<String> itemBigrams = bigrams((item.getSummary() == null ? "" : item.getSummary()) + " "
                + (item.getQuoteText() == null ? "" : item.getQuoteText()));
        if (itemBigrams.size() < 2) {
            return null;
        }
        Long bestPointId = null;
        int bestScore = 1;
        for (PackPoint point : points) {
            if (point == null || point.getId() == null) {
                continue;
            }
            Set<String> pointBigrams = bigrams((point.getPointName() == null ? "" : point.getPointName()) + " "
                    + (point.getConclusion() == null ? "" : point.getConclusion()));
            int score = 0;
            for (String bigram : itemBigrams) {
                if (pointBigrams.contains(bigram)) {
                    score++;
                }
            }
            if (score >= 2 && score > bestScore) {
                bestScore = score;
                bestPointId = point.getId();
            }
        }
        return bestPointId;
    }

    static Set<String> bigrams(String text) {
        Set<String> result = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        String normalized = text.toLowerCase(Locale.ROOT);
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                run.append(ch);
            } else {
                addBigrams(run, result);
            }
        }
        addBigrams(run, result);
        return result;
    }

    private static void addBigrams(StringBuilder run, Set<String> out) {
        for (int i = 0; i < run.length(); ) {
            int first = run.codePointAt(i);
            int firstLength = Character.charCount(first);
            if (i + firstLength >= run.length()) {
                break;
            }
            int second = run.codePointAt(i + firstLength);
            int secondLength = Character.charCount(second);
            out.add(run.substring(i, i + firstLength + secondLength));
            i += firstLength;
        }
        run.setLength(0);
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
        List<PackEmphasis> emphases = List.of();
        if (packEmphasisMapper != null) {
            List<PackEmphasis> rows = packEmphasisMapper.selectList(Wrappers.<PackEmphasis>lambdaQuery()
                    .eq(PackEmphasis::getPackId, pack.getId())
                    .orderByAsc(PackEmphasis::getOrderIndex)
                    .orderByAsc(PackEmphasis::getId));
            if (rows != null) {
                emphases = rows;
            }
        }
        List<PackPointQuestion> pointQuestions = List.of();
        if (packPointQuestionMapper != null) {
            List<PackPointQuestion> rows = packPointQuestionMapper.selectList(
                    Wrappers.<PackPointQuestion>lambdaQuery()
                            .eq(PackPointQuestion::getPackId, pack.getId())
                            .orderByAsc(PackPointQuestion::getId));
            if (rows != null) {
                pointQuestions = rows;
            }
        }
        PackView view = new PackView(pack, views, quickRefs, contrasts, supplements, emphases, pointQuestions);
        cache.put(view);
        return view;
    }

    public PackView getPack(String runId, Long userId) {
        PackView view = getPack(runId);
        if (studyProgressService == null || userId == null) {
            return view;
        }
        return view.withMasteredPointIds(studyProgressService.getProgress(runId, userId).masteredPointIds());
    }

    @Transactional
    public void applyReorganizedPoints(String runId, List<com.sujistudy.harness.PlannerAgent.ReorganizedItem> reorganized) {
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery()
                .eq(Pack::getRunId, runId)
                .last("LIMIT 1"));
        if (pack == null) {
            throw new IllegalArgumentException("复习笔记不存在");
        }
        List<PackPoint> existing = packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, pack.getId())
                .orderByAsc(PackPoint::getOrderIndex, PackPoint::getId));
        Map<Long, PackPoint> byId = new HashMap<>();
        for (PackPoint point : existing) {
            byId.put(point.getId(), point);
        }
        List<Map<String, String>> newOutline = new ArrayList<>();
        int order = 0;
        for (var item : reorganized) {
            PackPoint point = byId.get(item.id());
            if (point == null) {
                continue;
            }
            point.setSection(item.section());
            point.setPointName(item.pointName());
            point.setOrderIndex(order++);
            if (item.extractedDetail() != null && !item.extractedDetail().isBlank()) {
                String current = point.getConclusion() == null ? "" : point.getConclusion().strip();
                if (!current.contains(item.extractedDetail().strip())) {
                    point.setConclusion(current.isEmpty()
                            ? item.extractedDetail().strip()
                            : item.extractedDetail().strip() + "\n" + current);
                }
            }
            packPointMapper.updateById(point);
            newOutline.add(Map.of("section", item.section(), "point", item.pointName()));
        }
        pack.setStructureJson(buildStructure(newOutline));
        packMapper.updateById(pack);
        cache.invalidateAfterCommit(runId);
    }

    public List<com.sujistudy.harness.PlannerAgent.ReorganizedItem> listReorganizeItems(String runId) {
        Pack pack = packMapper.selectOne(Wrappers.<Pack>lambdaQuery()
                .eq(Pack::getRunId, runId)
                .last("LIMIT 1"));
        if (pack == null) {
            throw new IllegalArgumentException("复习笔记不存在");
        }
        List<PackPoint> existing = packPointMapper.selectList(Wrappers.<PackPoint>lambdaQuery()
                .eq(PackPoint::getPackId, pack.getId())
                .orderByAsc(PackPoint::getOrderIndex, PackPoint::getId));
        return existing.stream()
                .map(p -> new com.sujistudy.harness.PlannerAgent.ReorganizedItem(
                        p.getId(), p.getSection(), p.getPointName(), null))
                .toList();
    }

    public void invalidateCache(String runId) {
        cache.invalidateAfterCommit(runId);
    }

    public record NoteSummary(String runId, String title, String updatedAt, long pointCount) {}

    public record PackView(Pack pack, List<PackPointView> points,
                           List<PackQuickRef> quickRefs, List<ContrastView> contrasts,
                           List<SupplementView> supplements, List<PackEmphasis> emphases,
                           List<PackPointQuestion> pointQuestions, List<Long> masteredPointIds) {
        public PackView(Pack pack, List<PackPointView> points,
                        List<PackQuickRef> quickRefs, List<ContrastView> contrasts,
                        List<SupplementView> supplements) {
            this(pack, points, quickRefs, contrasts, supplements, List.of(), List.of(), List.of());
        }

        public PackView(Pack pack, List<PackPointView> points,
                        List<PackQuickRef> quickRefs, List<ContrastView> contrasts,
                        List<SupplementView> supplements, List<PackEmphasis> emphases) {
            this(pack, points, quickRefs, contrasts, supplements, emphases, List.of(), List.of());
        }

        public PackView(Pack pack, List<PackPointView> points,
                        List<PackQuickRef> quickRefs, List<ContrastView> contrasts,
                        List<SupplementView> supplements, List<PackEmphasis> emphases,
                        List<PackPointQuestion> pointQuestions) {
            this(pack, points, quickRefs, contrasts, supplements, emphases, pointQuestions, List.of());
        }

        public PackView {
            emphases = emphases == null ? List.of() : List.copyOf(emphases);
            pointQuestions = pointQuestions == null ? List.of() : List.copyOf(pointQuestions);
            masteredPointIds = masteredPointIds == null ? List.of() : List.copyOf(masteredPointIds);
        }

        public PackView withMasteredPointIds(List<Long> masteredPointIds) {
            return new PackView(pack, points, quickRefs, contrasts, supplements, emphases, pointQuestions,
                    masteredPointIds);
        }
    }

    public record PackPointView(PackPoint point, List<PackEvidence> evidences) {}

    public record ContrastView(Long id, String title, String leftName, String leftDesc,
                               String rightName, String rightDesc, List<PackContrastEvidence> leftEvidence,
                               List<PackContrastEvidence> rightEvidence) {}
}
