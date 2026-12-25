package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.TextNormalizer;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.llm.LlmTraceCollector;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
public class PlannerAgent implements HarnessAgent {
    static final int MAX_BATCH_CONTEXT_CHARS = 25_000;
    static final int MAX_UNIT_CHARS = 12_000;
    static final int MAX_TOTAL_OUTLINE_POINTS = 80;
    private static final int MAX_BATCH_CONCURRENCY = 2;
    private static final int MAX_QUESTION_LINE_CHARS = 600;
    private static final Pattern POINT_KEY_STRIP = Pattern.compile("[\\s\\p{Punct}，。、；：！？（）【】《》“”‘’·—…]+");

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final LlmSupport llmSupport;

    public PlannerAgent(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                        QuestionMapper questionMapper, VideoSegmentMapper videoSegmentMapper,
                        VideoFrameMapper videoFrameMapper, LlmSupport llmSupport) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
        this.llmSupport = llmSupport;
    }

    @Override
    public AgentRole role() {
        return AgentRole.PLANNER;
    }

    @Override
    public String execute(HarnessContext ctx) {
        List<Long> materialIds = ctx.materialIds() == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(
                ctx.materialIds().stream().filter(Objects::nonNull).toList()));
        List<Material> materials = new ArrayList<>();
        for (Long id : materialIds) {
            Material material = materialMapper.selectById(id);
            if (material != null) {
                materials.add(material);
            }
        }

        int maxUnitsPerMaterial = maxUnitsPerMaterial(materials.size());
        List<PlanUnit> units = new ArrayList<>();
        for (Material material : materials) {
            units.addAll(buildUnits(material, maxUnitsPerMaterial));
        }

        List<List<PlanUnit>> batches = packBatches(units);
        List<Map<String, String>> outline;
        if (batches.size() <= 1) {
            String context = batches.isEmpty() ? "" : joinUnits(batches.get(0));
            String prompt = buildSingleBatchPrompt(context);
            outline = parseOutline(llmSupport.completeJson(prompt));
        } else {
            outline = planMultiBatch(batches, materials.size());
            outline = reorganizeOutline(outline);
        }

        if (outline.isEmpty()) {
            throw new IllegalStateException("Planner 未产出有效大纲");
        }

        ctx.putState("outline", outline);
        try {
            return new ObjectMapper().writeValueAsString(outline);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outline", e);
        }
    }

    private List<Map<String, String>> planMultiBatch(List<List<PlanUnit>> batches, int materialCount) {
        int totalTarget = Math.min(MAX_TOTAL_OUTLINE_POINTS, Math.max(30, materialCount * 8));
        int minPerBatch = Math.max(4, totalTarget / batches.size());
        int maxPerBatch = Math.min(18, minPerBatch + 4);

        Long userId = UserContext.current();
        boolean ownKeyRequired = UserContext.requiresOwnKey();
        LlmTraceCollector trace = LlmTraceCollector.current();
        int threads = Math.min(MAX_BATCH_CONCURRENCY, batches.size());
        ExecutorService executor = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "planner-batch");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<CompletableFuture<List<Map<String, String>>>> futures = new ArrayList<>(batches.size());
            for (int i = 0; i < batches.size(); i++) {
                final int batchIndex = i;
                final String context = joinUnits(batches.get(i));
                final String prompt = buildMultiBatchPrompt(batchIndex + 1, batches.size(),
                        minPerBatch, maxPerBatch, context);
                futures.add(CompletableFuture.supplyAsync(
                        () -> withPropagatedContext(userId, ownKeyRequired, trace,
                                () -> parseOutline(llmSupport.completeJson(prompt))),
                        executor));
            }
            List<List<Map<String, String>>> perBatchOutlines = new ArrayList<>(batches.size());
            for (CompletableFuture<List<Map<String, String>>> future : futures) {
                perBatchOutlines.add(join(future));
            }
            return mergeBatchOutlines(perBatchOutlines, MAX_TOTAL_OUTLINE_POINTS);
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<Map<String, String>> mergeBatchOutlines(List<List<Map<String, String>>> perBatchOutlines,
                                                                int maxPoints) {
        Set<String> seenPointKeys = new HashSet<>();
        List<List<Map<String, String>>> dedupedByBatch = new ArrayList<>(perBatchOutlines.size());
        int total = 0;
        for (List<Map<String, String>> batchOutline : perBatchOutlines) {
            List<Map<String, String>> kept = new ArrayList<>();
            for (Map<String, String> entry : batchOutline) {
                String key = normalizePointKey(entry.get("point"));
                if (!key.isEmpty() && seenPointKeys.add(key)) {
                    kept.add(entry);
                    total++;
                }
            }
            if (!kept.isEmpty()) {
                dedupedByBatch.add(kept);
            }
        }

        List<Map<String, String>> selected;
        if (total <= maxPoints) {
            selected = new ArrayList<>(total);
            for (List<Map<String, String>> kept : dedupedByBatch) {
                selected.addAll(kept);
            }
        } else {
            selected = new ArrayList<>(maxPoints);
            int[] cursors = new int[dedupedByBatch.size()];
            while (selected.size() < maxPoints) {
                boolean progressed = false;
                for (int i = 0; i < dedupedByBatch.size() && selected.size() < maxPoints; i++) {
                    List<Map<String, String>> kept = dedupedByBatch.get(i);
                    if (cursors[i] < kept.size()) {
                        selected.add(kept.get(cursors[i]++));
                        progressed = true;
                    }
                }
                if (!progressed) {
                    break;
                }
            }
        }

        Map<String, List<Map<String, String>>> bySection = new LinkedHashMap<>();
        for (Map<String, String> entry : selected) {
            bySection.computeIfAbsent(entry.get("section"), ignored -> new ArrayList<>()).add(entry);
        }
        List<Map<String, String>> merged = new ArrayList<>(selected.size());
        for (List<Map<String, String>> sectionEntries : bySection.values()) {
            merged.addAll(sectionEntries);
        }
        return merged;
    }

    private static String normalizePointKey(String point) {
        if (point == null) {
            return "";
        }
        return POINT_KEY_STRIP.matcher(point.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static int maxUnitsPerMaterial(int materialCount) {
        if (materialCount <= 3) {
            return 3;
        }
        if (materialCount <= 8) {
            return 2;
        }
        return 1;
    }

    private List<PlanUnit> buildUnits(Material material, int maxUnits) {
        Long id = material.getId();
        MaterialType type = material.getMaterialType();
        if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
            List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, id).orderByAsc(MaterialBlock::getBlockIndex));
            List<String> lines = new ArrayList<>();
            if (blocks != null) {
                for (MaterialBlock block : blocks) {
                    if (block == null) {
                        continue;
                    }
                    String blockText = TextNormalizer.normalize(block.getText());
                    if (blockText != null && !blockText.isBlank()) {
                        lines.add(blockText);
                    }
                }
            }
            return buildLinearUnits("讲义", id, lines, maxUnits);
        }
        if (type == MaterialType.QUIZ || type == MaterialType.PAST_EXAM || type == MaterialType.ASSIGNMENT) {
            List<Question> questions = questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                    .eq(Question::getMaterialId, id).orderByAsc(Question::getBlockIndex));
            List<String> lines = new ArrayList<>();
            if (questions != null) {
                for (Question question : questions) {
                    if (question == null) {
                        continue;
                    }
                    String stem = TextNormalizer.normalize(question.getStem());
                    if (stem == null || stem.isBlank()) {
                        continue;
                    }
                    if (stem.length() > MAX_QUESTION_LINE_CHARS) {
                        stem = stem.substring(0, MAX_QUESTION_LINE_CHARS);
                    }
                    lines.add("题号:" + question.getQuestionNo() + " 题干:" + stem);
                }
            }
            return buildLinearUnits("题库", id, lines, maxUnits);
        }
        if (type == MaterialType.VIDEO) {
            return buildVideoUnits(id, maxUnits);
        }
        return List.of();
    }

    private List<PlanUnit> buildLinearUnits(String kindLabel, Long id, List<String> lines, int maxUnits) {
        if (lines.isEmpty()) {
            return List.of(new PlanUnit(id, "\n[" + kindLabel + " materialId=" + id + "]\n"));
        }
        int totalChars = joinedLength(lines);
        if (totalChars <= MAX_UNIT_CHARS) {
            return List.of(new PlanUnit(id, "\n[" + kindLabel + " materialId=" + id + "]\n" + String.join("\n", lines)));
        }
        int unitCount = Math.min(maxUnits, Math.max(1, (totalChars + MAX_UNIT_CHARS - 1) / MAX_UNIT_CHARS));
        if (unitCount == 1) {
            String sampled = sampleLines(lines, MAX_UNIT_CHARS);
            return List.of(new PlanUnit(id, "\n[" + kindLabel + " materialId=" + id + "]\n" + sampled));
        }

        List<List<String>> slices = partitionLinear(lines, unitCount);
        List<PlanUnit> units = new ArrayList<>(slices.size());
        for (int i = 0; i < slices.size(); i++) {
            String sampled = sampleLines(slices.get(i), MAX_UNIT_CHARS);
            if (!sampled.isEmpty()) {
                String header = "\n[" + kindLabel + " materialId=" + id
                        + " 片段 " + (i + 1) + "/" + slices.size() + "]\n";
                units.add(new PlanUnit(id, header + sampled));
            }
        }
        return units;
    }

    private List<PlanUnit> buildVideoUnits(Long id, int maxUnits) {
        List<VideoSegment> segments = videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                .eq(VideoSegment::getMaterialId, id).orderByAsc(VideoSegment::getStartMs));
        List<VideoFrame> frames = videoFrameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                .eq(VideoFrame::getMaterialId, id).orderByAsc(VideoFrame::getTsMs));

        List<TimedLine> speechLines = new ArrayList<>();
        if (segments != null) {
            for (VideoSegment segment : segments) {
                if (segment == null || segment.getStartMs() == null || segment.getEndMs() == null) {
                    continue;
                }
                String segmentText = TextNormalizer.normalize(segment.getText());
                if (segmentText != null && !segmentText.isBlank()) {
                    String line = "语音 " + formatTimestamp(segment.getStartMs()) + "-"
                            + formatTimestamp(segment.getEndMs()) + " " + segmentText;
                    speechLines.add(new TimedLine(segment.getStartMs(), line));
                }
            }
        }
        List<TimedLine> frameLines = new ArrayList<>();
        String lastFrameText = null;
        if (frames != null) {
            for (VideoFrame frame : frames) {
                if (frame == null || frame.getTsMs() == null) {
                    continue;
                }
                String frameText = TextNormalizer.normalize(frame.getText());
                if (frameText == null || frameText.isBlank() || frameText.equals(lastFrameText)) {
                    continue;
                }
                lastFrameText = frameText;
                String line = "画面 " + formatTimestamp(frame.getTsMs()) + " " + frameText;
                frameLines.add(new TimedLine(frame.getTsMs(), line));
            }
        }

        if (speechLines.isEmpty() && frameLines.isEmpty()) {
            return List.of(new PlanUnit(id, "\n[视频 materialId=" + id + "]\n"));
        }

        int speechChars = timedJoinedLength(speechLines);
        int frameChars = timedJoinedLength(frameLines);
        int totalChars = speechChars + frameChars + (!speechLines.isEmpty() && !frameLines.isEmpty() ? 1 : 0);
        if (totalChars <= MAX_UNIT_CHARS) {
            String body = combineSpeechAndFrames(extractTexts(speechLines), extractTexts(frameLines), MAX_UNIT_CHARS);
            return List.of(new PlanUnit(id, "\n[视频 materialId=" + id + "]\n" + body));
        }

        int unitCount = Math.min(maxUnits, Math.max(1, (totalChars + MAX_UNIT_CHARS - 1) / MAX_UNIT_CHARS));
        if (unitCount == 1) {
            String body = combineSpeechAndFrames(extractTexts(speechLines), extractTexts(frameLines), MAX_UNIT_CHARS);
            return List.of(new PlanUnit(id, "\n[视频 materialId=" + id + "]\n" + body));
        }

        long minTs = Long.MAX_VALUE;
        long maxTs = Long.MIN_VALUE;
        for (TimedLine line : speechLines) {
            minTs = Math.min(minTs, line.tsMs());
            maxTs = Math.max(maxTs, line.tsMs());
        }
        for (TimedLine line : frameLines) {
            minTs = Math.min(minTs, line.tsMs());
            maxTs = Math.max(maxTs, line.tsMs());
        }

        List<List<String>> speechBuckets = new ArrayList<>(unitCount);
        List<List<String>> frameBuckets = new ArrayList<>(unitCount);
        for (int i = 0; i < unitCount; i++) {
            speechBuckets.add(new ArrayList<>());
            frameBuckets.add(new ArrayList<>());
        }

        if (maxTs > minTs) {
            double span = (double) (maxTs - minTs) / unitCount;
            for (TimedLine line : speechLines) {
                int bucket = Math.min(unitCount - 1, (int) ((line.tsMs() - minTs) / span));
                speechBuckets.get(bucket).add(line.text());
            }
            for (TimedLine line : frameLines) {
                int bucket = Math.min(unitCount - 1, (int) ((line.tsMs() - minTs) / span));
                frameBuckets.get(bucket).add(line.text());
            }
        } else {
            distributeByIndex(speechLines, speechBuckets);
            distributeByIndex(frameLines, frameBuckets);
        }

        List<String> nonEmptyBodies = new ArrayList<>(unitCount);
        for (int i = 0; i < unitCount; i++) {
            if (speechBuckets.get(i).isEmpty() && frameBuckets.get(i).isEmpty()) {
                continue;
            }
            String body = combineSpeechAndFrames(speechBuckets.get(i), frameBuckets.get(i), MAX_UNIT_CHARS);
            if (!body.isEmpty()) {
                nonEmptyBodies.add(body);
            }
        }
        if (nonEmptyBodies.isEmpty()) {
            return List.of(new PlanUnit(id, "\n[视频 materialId=" + id + "]\n"));
        }
        if (nonEmptyBodies.size() == 1) {
            return List.of(new PlanUnit(id, "\n[视频 materialId=" + id + "]\n" + nonEmptyBodies.get(0)));
        }
        List<PlanUnit> units = new ArrayList<>(nonEmptyBodies.size());
        for (int i = 0; i < nonEmptyBodies.size(); i++) {
            String header = "\n[视频 materialId=" + id + " 时段 " + (i + 1) + "/" + nonEmptyBodies.size() + "]\n";
            units.add(new PlanUnit(id, header + nonEmptyBodies.get(i)));
        }
        return units;
    }

    private static void distributeByIndex(List<TimedLine> lines, List<List<String>> buckets) {
        int bucketCount = buckets.size();
        for (int i = 0; i < lines.size(); i++) {
            int bucket = Math.min(bucketCount - 1, (int) ((long) i * bucketCount / Math.max(1, lines.size())));
            buckets.get(bucket).add(lines.get(i).text());
        }
    }

    private static String combineSpeechAndFrames(List<String> speechLines, List<String> frameLines, int budget) {
        if (speechLines.isEmpty()) {
            return sampleLines(frameLines, budget);
        }
        if (frameLines.isEmpty()) {
            return sampleLines(speechLines, budget);
        }
        int speechRaw = joinedLength(speechLines);
        int frameRaw = joinedLength(frameLines);
        if (speechRaw + 1 + frameRaw <= budget) {
            return String.join("\n", speechLines) + "\n" + String.join("\n", frameLines);
        }
        int usable = Math.max(2, budget - 1);
        int frameBudget = Math.min(frameRaw, Math.max(1, usable / 3));
        int speechBudget = Math.min(speechRaw, Math.max(1, usable - frameBudget));
        int leftover = usable - speechBudget - frameBudget;
        if (leftover > 0) {
            if (frameRaw > frameBudget) {
                int extra = Math.min(leftover, frameRaw - frameBudget);
                frameBudget += extra;
                leftover -= extra;
            }
            if (leftover > 0 && speechRaw > speechBudget) {
                speechBudget += Math.min(leftover, speechRaw - speechBudget);
            }
        }
        String sampledSpeech = sampleLines(speechLines, speechBudget);
        String sampledFrames = sampleLines(frameLines, frameBudget);
        if (sampledSpeech.isEmpty()) {
            return sampledFrames;
        }
        if (sampledFrames.isEmpty()) {
            return sampledSpeech;
        }
        return sampledSpeech + "\n" + sampledFrames;
    }

    static String sampleLines(List<String> lines, int budget) {
        if (lines == null || lines.isEmpty() || budget <= 0) {
            return "";
        }
        int rawLength = joinedLength(lines);
        if (rawLength <= budget) {
            return String.join("\n", lines);
        }
        if (lines.size() == 1) {
            String single = lines.get(0);
            return single.length() > budget ? single.substring(0, budget) : single;
        }

        int maxLineChars = lines.size() <= 6
                ? Math.max(120, (budget - lines.size()) / lines.size())
                : Math.max(120, Math.min(800, budget / 6));
        List<String> clamped = new ArrayList<>(lines.size());
        for (String line : lines) {
            clamped.add(line.length() > maxLineChars ? line.substring(0, maxLineChars) : line);
        }
        if (joinedLength(clamped) <= budget) {
            return String.join("\n", clamped);
        }

        int lo = 1;
        int hi = clamped.size();
        int best = 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (sampledJoinedLength(clamped, mid) <= budget) {
                best = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }

        StringBuilder out = new StringBuilder(Math.min(budget, rawLength));
        int n = clamped.size();
        for (int i = 0; i < best; i++) {
            int index = best == 1 ? 0 : (int) Math.round((double) i * (n - 1) / (best - 1));
            String line = clamped.get(index);
            if (!out.isEmpty()) {
                if (out.length() + 1 >= budget) {
                    break;
                }
                out.append('\n');
            }
            int remaining = budget - out.length();
            if (remaining <= 0) {
                break;
            }
            out.append(line, 0, Math.min(line.length(), remaining));
        }
        return out.toString();
    }

    private static int sampledJoinedLength(List<String> lines, int count) {
        int n = lines.size();
        int total = 0;
        for (int i = 0; i < count; i++) {
            int index = count == 1 ? 0 : (int) Math.round((double) i * (n - 1) / (count - 1));
            if (i > 0) {
                total++;
            }
            total += lines.get(index).length();
        }
        return total;
    }

    private static List<List<String>> partitionLinear(List<String> lines, int unitCount) {
        if (lines.size() == 1) {
            String text = lines.get(0);
            int partLen = (text.length() + unitCount - 1) / unitCount;
            List<List<String>> parts = new ArrayList<>(unitCount);
            for (int start = 0; start < text.length(); start += partLen) {
                parts.add(List.of(text.substring(start, Math.min(text.length(), start + partLen))));
            }
            return parts;
        }
        int totalChars = joinedLength(lines);
        int targetPerSlice = Math.max(1, (totalChars + unitCount - 1) / unitCount);
        List<List<String>> slices = new ArrayList<>(unitCount);
        List<String> current = new ArrayList<>();
        int currentChars = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int remainingLines = lines.size() - i;
            int remainingSlices = unitCount - slices.size() - 1;
            if (!current.isEmpty() && remainingSlices > 0
                    && (currentChars >= targetPerSlice || remainingLines <= remainingSlices)) {
                slices.add(current);
                current = new ArrayList<>();
                currentChars = 0;
            }
            current.add(line);
            currentChars += line.length() + 1;
        }
        if (!current.isEmpty()) {
            slices.add(current);
        }
        return slices;
    }

    private static List<List<PlanUnit>> packBatches(List<PlanUnit> units) {
        if (units.isEmpty()) {
            return List.of();
        }
        List<List<PlanUnit>> batches = new ArrayList<>();
        List<PlanUnit> current = new ArrayList<>();
        int currentChars = 0;
        for (PlanUnit unit : units) {
            int unitLen = unit.text().length();
            if (!current.isEmpty() && currentChars + unitLen > MAX_BATCH_CONTEXT_CHARS) {
                batches.add(current);
                current = new ArrayList<>();
                currentChars = 0;
            }
            current.add(unit);
            currentChars += unitLen;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    private static String joinUnits(List<PlanUnit> units) {
        StringBuilder sb = new StringBuilder();
        for (PlanUnit unit : units) {
            sb.append(unit.text());
        }
        return sb.toString();
    }

    private static String buildSingleBatchPrompt(String context) {
        return "你是备考资料整理助手。仅依据下面的材料，整理出 20 到 30 个考点，并按章节分组。"
                + "只输出严格 JSON，不要代码块：{\"sections\":[{\"title\":\"章节名\",\"points\":[\"考点1\",\"考点2\"]}]}。"
                + "考点应是可复习的知识单元，不要把单道计算例题列为考点。"
                + "每个考点只描述一个知识单元，禁止用「与」「和」「及」「、」把两个独立概念拼成一个考点"
                + "（如「交换方式与时延计算」）；需要对比的概念留给易错辨析。"
                + "每个考点名称为 6 到 18 个字，尽量覆盖材料的主要章节。材料：\n"
                + context;
    }

    private static String buildMultiBatchPrompt(int batchNo, int totalBatches,
                                                int minPoints, int maxPoints, String context) {
        return "你是备考资料整理助手。以下为全部备考材料的第 " + batchNo + "/" + totalBatches + " 批。"
                + "仅依据下面这一批材料，整理出 " + minPoints + " 到 " + maxPoints + " 个考点，并按章节分组。"
                + "必须兼顾本批中出现的每一份视频、讲义与题库材料，不要遗漏靠后的材料或视频后半段内容。"
                + "只输出严格 JSON，不要代码块：{\"sections\":[{\"title\":\"章节名\",\"points\":[\"考点1\",\"考点2\"]}]}。"
                + "考点应是可复习的知识单元，不要把单道计算例题列为考点。"
                + "每个考点只描述一个知识单元，禁止用「与」「和」「及」「、」把两个独立概念拼成一个考点"
                + "（如「交换方式与时延计算」）；需要对比的概念留给易错辨析。"
                + "每个考点名称为 6 到 18 个字。材料：\n"
                + context;
    }

    public List<Map<String, String>> reorganizeOutline(List<Map<String, String>> entries) {
        if (entries == null || entries.size() <= 1) {
            return entries == null ? List.of() : entries;
        }
        List<Map<String, String>> cleaned = new ArrayList<>(entries.size());
        for (Map<String, String> entry : entries) {
            String section = Objects.toString(entry.get("section"), "").strip();
            CleanedTitle title = cleanPointName(entry.get("point"));
            if (!title.title().isEmpty()) {
                cleaned.add(Map.of("section", section.isEmpty() ? "综合考点" : section, "point", title.title()));
            }
        }
        if (cleaned.size() <= 1) {
            return cleaned;
        }
        String prompt = buildReorganizePrompt(cleaned);
        try {
            JsonNode root = llmSupport.completeJson(prompt);
            List<Map<String, String>> reorganized = applyReorganizedIds(cleaned, root);
            if (!reorganized.isEmpty()) {
                return reorganized;
            }
        } catch (RuntimeException ignored) {
            // 归并失败时回退到确定性章节排序，不阻断复习包产出。
        }
        return sortBySectionOrder(cleaned);
    }

    public List<ReorganizedItem> reorganizeIndexedPoints(List<ReorganizedItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<Map<String, String>> entries = new ArrayList<>(items.size());
        for (ReorganizedItem item : items) {
            CleanedTitle cleaned = cleanPointName(item.pointName());
            entries.add(Map.of("section", Objects.toString(item.section(), "综合考点"),
                    "point", cleaned.title()));
        }
        String prompt = buildReorganizePrompt(entries);
        List<Integer> orderedIndexes = new ArrayList<>(items.size());
        List<String> newSections = new ArrayList<>(items.size());
        try {
            JsonNode root = llmSupport.completeJson(prompt);
            boolean[] used = new boolean[items.size()];
            for (JsonNode sectionNode : root.path("sections")) {
                String title = sectionNode.path("title").asText("").strip();
                JsonNode ids = sectionNode.path("ids");
                if (title.isEmpty() || !ids.isArray()) {
                    continue;
                }
                for (JsonNode idNode : ids) {
                    if (!idNode.isIntegralNumber()) {
                        continue;
                    }
                    int idx = idNode.intValue();
                    if (idx >= 0 && idx < items.size() && !used[idx]) {
                        used[idx] = true;
                        orderedIndexes.add(idx);
                        newSections.add(title);
                    }
                }
            }
            for (int i = 0; i < items.size(); i++) {
                if (!used[i]) {
                    orderedIndexes.add(i);
                    newSections.add(Objects.toString(items.get(i).section(), "综合考点"));
                }
            }
        } catch (RuntimeException ignored) {
            orderedIndexes.clear();
            newSections.clear();
        }
        if (orderedIndexes.isEmpty()) {
            List<Integer> sorted = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                sorted.add(i);
            }
            sorted.sort((a, b) -> compareSectionTitles(items.get(a).section(), items.get(b).section()));
            List<ReorganizedItem> fallback = new ArrayList<>(items.size());
            for (int idx : sorted) {
                ReorganizedItem item = items.get(idx);
                CleanedTitle cleaned = cleanPointName(item.pointName());
                fallback.add(new ReorganizedItem(item.id(), item.section(), cleaned.title(), cleaned.detail()));
            }
            return fallback;
        }
        List<ReorganizedItem> result = new ArrayList<>(items.size());
        for (int i = 0; i < orderedIndexes.size(); i++) {
            ReorganizedItem original = items.get(orderedIndexes.get(i));
            CleanedTitle cleaned = cleanPointName(original.pointName());
            result.add(new ReorganizedItem(original.id(), newSections.get(i), cleaned.title(), cleaned.detail()));
        }
        return result;
    }

    private static String buildReorganizePrompt(List<Map<String, String>> entries) {
        StringBuilder prompt = new StringBuilder("你是备考课程大纲编辑。请把下面的考点列表整理成逻辑清晰、章节命名统一且按教材/课程先后顺序排列的目录。\n"
                + "要求：\n"
                + "1. 合并同义或重复章节（例如「第4章 数据链路层」「数据链路层」「数据链路层流量控制协议」可归入同一章或合理连续子章），避免同名或零碎小节。\n"
                + "2. 按知识递进顺序排列章节（如概论→基础/物理层→链路层→网络层→传输层→应用层）。\n"
                + "3. 必须保留下方所有编号，每个编号只能出现一次，不要遗漏或编造编号。\n"
                + "4. 只输出严格 JSON，不要代码块：{\"sections\":[{\"title\":\"统一章节名\",\"ids\":[0,1]}]}。\n"
                + "考点列表：\n");
        for (int i = 0; i < entries.size(); i++) {
            Map<String, String> item = entries.get(i);
            prompt.append(i).append(" | ").append(item.get("section")).append(" | ").append(item.get("point")).append('\n');
        }
        return prompt.toString();
    }

    private static List<Map<String, String>> applyReorganizedIds(List<Map<String, String>> entries, JsonNode root) {
        if (root == null) {
            return List.of();
        }
        boolean[] used = new boolean[entries.size()];
        List<Map<String, String>> result = new ArrayList<>(entries.size());
        for (JsonNode sectionNode : root.path("sections")) {
            String title = sectionNode.path("title").asText("").strip();
            JsonNode ids = sectionNode.path("ids");
            if (title.isEmpty() || !ids.isArray()) {
                continue;
            }
            for (JsonNode idNode : ids) {
                if (!idNode.isIntegralNumber()) {
                    continue;
                }
                int idx = idNode.intValue();
                if (idx >= 0 && idx < entries.size() && !used[idx]) {
                    used[idx] = true;
                    result.add(Map.of("section", title, "point", entries.get(idx).get("point")));
                }
            }
        }
        if (result.isEmpty()) {
            return List.of();
        }
        for (int i = 0; i < entries.size(); i++) {
            if (!used[i]) {
                result.add(entries.get(i));
            }
        }
        return result;
    }

    private static List<Map<String, String>> sortBySectionOrder(List<Map<String, String>> entries) {
        Map<String, List<Map<String, String>>> bySection = new LinkedHashMap<>();
        for (Map<String, String> entry : entries) {
            bySection.computeIfAbsent(entry.get("section"), ignored -> new ArrayList<>()).add(entry);
        }
        List<String> sections = new ArrayList<>(bySection.keySet());
        sections.sort(PlannerAgent::compareSectionTitles);
        List<Map<String, String>> sorted = new ArrayList<>(entries.size());
        for (String section : sections) {
            sorted.addAll(bySection.get(section));
        }
        return sorted;
    }

    private static int compareSectionTitles(String a, String b) {
        int oa = sectionOrderRank(a);
        int ob = sectionOrderRank(b);
        if (oa != ob) {
            return Integer.compare(oa, ob);
        }
        return Objects.toString(a, "").compareTo(Objects.toString(b, ""));
    }

    private static int sectionOrderRank(String section) {
        if (section == null || section.isBlank()) {
            return 9999;
        }
        String s = section.strip();
        if (s.contains("概论") || s.contains("概述") || s.contains("导论") || s.contains("绪论")) {
            return 100;
        }
        java.util.regex.Matcher num = Pattern.compile("第\\s*([0-9一二三四五六七八九十]+)\\s*[章讲篇]").matcher(s);
        if (num.find()) {
            return chapterNumber(num.group(1)) * 100;
        }
        java.util.regex.Matcher dot = Pattern.compile("^(\\d+)\\.(\\d+)").matcher(s);
        if (dot.find()) {
            return Integer.parseInt(dot.group(1)) * 100 + Integer.parseInt(dot.group(2));
        }
        return 5000;
    }

    private static int chapterNumber(String token) {
        return switch (token) {
            case "一" -> 1;
            case "二" -> 2;
            case "三" -> 3;
            case "四" -> 4;
            case "五" -> 5;
            case "六" -> 6;
            case "七" -> 7;
            case "八" -> 8;
            case "九" -> 9;
            case "十" -> 10;
            default -> {
                try {
                    yield Integer.parseInt(token);
                } catch (NumberFormatException ignored) {
                    yield 50;
                }
            }
        };
    }

    public static CleanedTitle cleanPointName(String raw) {
        if (raw == null) {
            return new CleanedTitle("", null);
        }
        String text = raw.strip();
        if (text.isEmpty()) {
            return new CleanedTitle("", null);
        }
        int colon = Math.min(
                text.indexOf('：') >= 0 ? text.indexOf('：') : Integer.MAX_VALUE,
                text.indexOf(':') >= 0 ? text.indexOf(':') : Integer.MAX_VALUE);
        if (colon != Integer.MAX_VALUE && colon >= 4) {
            String head = text.substring(0, colon).strip();
            String tail = text.substring(colon + 1).strip();
            if (!head.isEmpty() && head.length() <= 32) {
                return new CleanedTitle(head, tail.isEmpty() ? null : tail);
            }
        }
        if (text.length() > 32) {
            int cut = -1;
            for (int i = 6; i < Math.min(text.length(), 32); i++) {
                char c = text.charAt(i);
                if (c == '；' || c == '。' || c == '，' || c == ';' || c == ',') {
                    cut = i;
                    break;
                }
            }
            String head = (cut > 0 ? text.substring(0, cut) : text.substring(0, 28)).strip();
            return new CleanedTitle(head, text);
        }
        return new CleanedTitle(text, null);
    }

    public record CleanedTitle(String title, String detail) {}

    public record ReorganizedItem(Long id, String section, String pointName, String extractedDetail) {}

    private static List<Map<String, String>> parseOutline(JsonNode root) {
        List<Map<String, String>> outline = new ArrayList<>();
        if (root == null) {
            return outline;
        }
        for (JsonNode section : root.path("sections")) {
            String title = section.path("title").asText("");
            JsonNode points = section.path("points");
            if (title.isBlank() || !points.isArray()) {
                continue;
            }
            for (JsonNode point : points) {
                if (point.isTextual() && !point.textValue().isBlank()) {
                    CleanedTitle cleaned = cleanPointName(point.textValue());
                    if (!cleaned.title().isEmpty()) {
                        outline.add(Map.of("section", title.strip(), "point", cleaned.title()));
                    }
                }
            }
        }
        return outline;
    }

    private static List<String> extractTexts(List<TimedLine> lines) {
        List<String> result = new ArrayList<>(lines.size());
        for (TimedLine line : lines) {
            result.add(line.text());
        }
        return result;
    }

    private static int timedJoinedLength(List<TimedLine> lines) {
        int total = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                total++;
            }
            total += lines.get(i).text().length();
        }
        return total;
    }

    private static int joinedLength(List<String> lines) {
        int total = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                total++;
            }
            total += lines.get(i).length();
        }
        return total;
    }

    private static <T> T withPropagatedContext(Long userId, boolean ownKeyRequired, LlmTraceCollector trace,
                                               Supplier<T> action) {
        UserContext.set(userId, ownKeyRequired);
        LlmTraceCollector.set(trace);
        try {
            return action.get();
        } finally {
            UserContext.clear();
            LlmTraceCollector.clear();
        }
    }

    private static <T> T join(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }
    }

    private static String formatTimestamp(long millis) {
        long seconds = millis / 1_000;
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private record TimedLine(long tsMs, String text) {}

    private record PlanUnit(Long materialId, String text) {}
}
