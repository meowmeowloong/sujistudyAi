package com.sujistudy.harness;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.llm.LlmTraceCollector;
import com.sujistudy.service.EvidenceValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class ExaminerAgent implements HarnessAgent {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExaminerAgent.class);
    private static final int CONTRAST_POINT_LIMIT = 30;
    private static final int CONTRAST_TARGET = 8;

    private static final int QUICK_REF_BATCH_SIZE = 40;
    private static final int QUICK_REF_BATCH_LIMIT = 15;
    private static final int QUICK_REF_LIMIT = 60;
    private static final int QUICK_REF_MAX_LIMIT = 120;
    private static final Pattern MATERIAL_ID_PATTERN = Pattern.compile("\"materialId\"\\s*:\\s*\"?(\\d+)\"?");

    private final LlmSupport llmSupport;
    private final EvidenceValidator evidenceValidator;
    private final QuickRefBuilder quickRefBuilder;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ExaminerAgent(LlmSupport llmSupport, EvidenceValidator evidenceValidator, QuickRefBuilder quickRefBuilder) {
        this.llmSupport = llmSupport;
        this.evidenceValidator = evidenceValidator;
        this.quickRefBuilder = quickRefBuilder;
    }

    public record Contrast(String title, String leftName, String leftDesc, String rightName, String rightDesc,
                           List<Map<String, String>> leftEvidence, List<Map<String, String>> rightEvidence) {}

    @Override
    public AgentRole role() {
        return AgentRole.EXAMINER;
    }

    @Override
    public String execute(HarnessContext ctx) {
        Long userId = UserContext.current();
        boolean ownKeyRequired = UserContext.requiresOwnKey();
        LlmTraceCollector trace = LlmTraceCollector.current();
        ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "examiner-agent");
            thread.setDaemon(true);
            return thread;
        });
        try {
            CompletableFuture<List<Contrast>> contrastsFuture = CompletableFuture.supplyAsync(
                    () -> withPropagatedContext(userId, ownKeyRequired, trace, () -> buildContrasts(ctx)), executor);
            CompletableFuture<List<QuickRefBuilder.Candidate>> quickRefsFuture = CompletableFuture.supplyAsync(
                    () -> withPropagatedContext(userId, ownKeyRequired, trace,
                            () -> selectQuickRefs(quickRefBuilder.candidates(ctx.materialIds()))), executor);
            List<Contrast> contrasts = join(contrastsFuture);
            List<QuickRefBuilder.Candidate> quickRefs = join(quickRefsFuture);
            ctx.putState("contrasts", contrasts);
            ctx.putState("quickRefs", quickRefs);
            try {
                return objectMapper.writeValueAsString(contrasts);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize contrasts", e);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Contrast> buildContrasts(HarnessContext ctx) {
        List<Map<String, Object>> aligned = (List<Map<String, Object>>) ctx.getState("aligned");
        List<Contrast> contrasts = new ArrayList<>();
        if (aligned != null && aligned.size() >= 2) {
            Set<String> seen = new LinkedHashSet<>();
            List<ClaimBatch> batches = (List<ClaimBatch>) ctx.getState("batches");
            // Writer 的初次生成和重写都保留 aligned 的考点顺序。
            List<NoteClaim> allNotes = batches == null ? List.of() : batches.stream()
                    .flatMap(batch -> batch.claims().stream()).toList();
            List<Integer> selectedIndexes = selectContrastPointIndexes(aligned, CONTRAST_POINT_LIMIT);
            List<Map<String, Object>> points = new ArrayList<>(selectedIndexes.size());
            List<NoteClaim> notes = new ArrayList<>(selectedIndexes.size());
            for (int index : selectedIndexes) {
                points.add(aligned.get(index));
                notes.add(index < allNotes.size() ? allNotes.get(index) : null);
            }
            collect(points, notes, "输出 8 到 10 组。", seen, contrasts);
            LOGGER.info("易错辨析首轮产出 {} 组", contrasts.size());
            if (contrasts.size() < CONTRAST_TARGET) {
                String titles = contrasts.stream().map(Contrast::title)
                        .filter(title -> title != null && !title.isBlank()).collect(Collectors.joining("、"));
                collect(points, notes, "请补足到 8 组，排除已有编号对（左右顺序不限）："
                        + (seen.isEmpty() ? "无" : String.join("、", seen)) + "\n已有标题："
                        + (titles.isEmpty() ? "无" : titles) + "\n当前已有 " + contrasts.size() + " 组。",
                        seen, contrasts);
                LOGGER.info("易错辨析补充后共 {} 组", contrasts.size());
            }
            if (contrasts.size() < CONTRAST_TARGET) {
                fillFromNotes(points, notes, seen, contrasts);
                LOGGER.info("兜底补足后共 {} 组", contrasts.size());
            }
        }
        return contrasts;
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

    private static List<Integer> selectContrastPointIndexes(List<Map<String, Object>> aligned, int limit) {
        if (aligned.size() <= limit) {
            List<Integer> all = new ArrayList<>(aligned.size());
            for (int i = 0; i < aligned.size(); i++) {
                all.add(i);
            }
            return all;
        }
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < aligned.size(); i++) {
            Map<String, Object> point = aligned.get(i);
            String materialKey = primaryMaterialId(point);
            String sectionKey = Objects.toString(point.get("section"), "");
            String groupKey = materialKey + "|" + sectionKey;
            groups.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(i);
        }
        List<List<Integer>> bucketList = new ArrayList<>(groups.values());
        int[] cursors = new int[bucketList.size()];
        List<Integer> selected = new ArrayList<>(limit);
        while (selected.size() < limit) {
            boolean progressed = false;
            for (int i = 0; i < bucketList.size() && selected.size() < limit; i++) {
                List<Integer> bucket = bucketList.get(i);
                if (cursors[i] < bucket.size()) {
                    selected.add(bucket.get(cursors[i]++));
                    progressed = true;
                }
            }
            if (!progressed) {
                break;
            }
        }
        selected.sort(Integer::compareTo);
        return selected;
    }

    private static String primaryMaterialId(Map<String, Object> point) {
        List<Map<String, String>> evs = evidenceOf(point);
        for (Map<String, String> ev : evs) {
            String materialId = ev.get("materialId");
            if (materialId != null && !materialId.isBlank()) {
                return materialId;
            }
            String fromLocator = extractMaterialId(ev.get("locatorJson"));
            if (!fromLocator.isEmpty()) {
                return fromLocator;
            }
        }
        return "";
    }

    private static String extractMaterialId(String locatorJson) {
        if (locatorJson == null || locatorJson.isBlank()) {
            return "";
        }
        Matcher matcher = MATERIAL_ID_PATTERN.matcher(locatorJson);
        return matcher.find() ? matcher.group(1) : "";
    }

    private List<QuickRefBuilder.Candidate> selectQuickRefs(List<QuickRefBuilder.Candidate> candidates) {
        Set<String> distinctMaterials = new HashSet<>();
        for (QuickRefBuilder.Candidate candidate : candidates) {
            String matId = extractMaterialId(candidate.locatorJson());
            if (!matId.isEmpty()) {
                distinctMaterials.add(matId);
            }
        }
        int effectiveLimit = Math.min(QUICK_REF_MAX_LIMIT,
                Math.max(QUICK_REF_LIMIT, distinctMaterials.size() * 8));
        List<QuickRefBuilder.Candidate> quickRefs = new ArrayList<>();
        Map<String, Integer> countsByLocator = new HashMap<>();
        for (int start = 0; start < candidates.size() && quickRefs.size() < effectiveLimit;
             start += QUICK_REF_BATCH_SIZE) {
            int end = Math.min(start + QUICK_REF_BATCH_SIZE, candidates.size());
            StringBuilder prompt = new StringBuilder("""
                    以下是从讲义、课件与课程录像切出的候选句。只挑选真正适合考前速查表的定义、定理、公式和关键结论。
                    排除例题计算步骤、习题、目录、口水话和残缺半句。每批最多挑选 %d 条。
                    以数字序号开头的操作步骤、含有 cwnd 或 ssthresh 的例题推导、只有计算过程的句子一律不选。
                    候选必须能脱离上下文独立看懂；缺少主语、以「描述」开头、只有一个公式没有解释的句子不选；同一概念只保留一条最完整的。
                    只输出严格 JSON，例如 {"picks":[3,7,12]}。数字对应本批候选行开头的 C 编号（不含 C）。
                    """.formatted(QUICK_REF_BATCH_LIMIT));
            for (int i = start; i < end; i++) {
                prompt.append('C').append(i).append(": ").append(candidates.get(i).content()).append('\n');
            }

            JsonNode picks = llmSupport.completeJson(prompt.toString()).path("picks");
            if (!picks.isArray()) {
                continue;
            }
            Set<Integer> picked = new HashSet<>();
            for (JsonNode pick : picks) {
                int i = index(pick);
                if (i >= start && i < end && picked.add(i)) {
                    QuickRefBuilder.Candidate candidate = candidates.get(i);
                    String locator = candidate.locatorJson();
                    int count = countsByLocator.getOrDefault(locator, 0);
                    if (count < 2) {
                        quickRefs.add(candidate);
                        countsByLocator.put(locator, count + 1);
                    }
                    if (picked.size() == QUICK_REF_BATCH_LIMIT || quickRefs.size() == effectiveLimit) {
                        break;
                    }
                }
            }
        }
        return quickRefs;
    }

    private void collect(List<Map<String, Object>> points, List<NoteClaim> notes, String instruction,
                         Set<String> seen, List<Contrast> contrasts) {
        StringBuilder prompt = new StringBuilder("""
                    从以下考点中找出最容易被混淆的相似概念配对。每组两侧各用 1 到 2 句说明区别，说明中不要出现「证据」二字。
                    配对必须是同一类事物且容易混淆，例如协议与协议、算法与算法、设备与设备、定理与定理。
                    两章内容毫不相干时不配对，只有两侧概念确实同属一类时才允许跨章节配对。
                    每组两侧说明必须基于各自的笔记结论，不得编造结论里没有的性质。
                    leftIndex 和 rightIndex 必须使用所列考点的编号。只输出严格 JSON，不要解释，格式如下：
                    {"contrasts":[{"title":"TCP 与 UDP 的区别","leftName":"TCP","leftDistinction":"……","rightName":"UDP","rightDistinction":"……","leftIndex":2,"rightIndex":5}]}
                    """);
        for (int i = 0; i < points.size(); i++) {
            Map<String, Object> point = points.get(i);
            NoteClaim note = i < notes.size() ? notes.get(i) : null;
            String conclusion = note == null ? null : note.conclusion();
            prompt.append("编号 ").append(i).append(" | ").append(point.get("section"))
                    .append(" | ").append(point.get("point")).append(" | ")
                    .append(conclusion == null || conclusion.isBlank() ? "无" : truncate(conclusion, 120).replaceAll("\\R", " "))
                    .append('\n');
        }

        prompt.append(instruction).append("\n编号范围 0 到 ").append(points.size() - 1);
        JsonNode root = llmSupport.completeJson(prompt.toString());
        JsonNode items = root.path("contrasts");
        if (!items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            if (contrasts.size() == 16) {
                return;
            }
            int left = index(item.path("leftIndex"));
            int right = index(item.path("rightIndex"));
            if (left < 0 || right < 0 || left >= points.size() || right >= points.size() || left == right) {
                continue;
            }
            String key = Math.min(left, right) + ":" + Math.max(left, right);
            String leftName = item.path("leftName").asText("");
            String rightName = item.path("rightName").asText("");
            String leftDistinction = item.path("leftDistinction").asText("");
            String rightDistinction = item.path("rightDistinction").asText("");
            if (leftDistinction.trim().isEmpty() || rightDistinction.trim().isEmpty()
                    || seen.contains(key) || leftName.isBlank() || rightName.isBlank()) {
                continue;
            }
            List<Map<String, String>> leftEvidence = validEvidence(points.get(left));
            List<Map<String, String>> rightEvidence = validEvidence(points.get(right));
            if (leftEvidence.isEmpty() || rightEvidence.isEmpty()) {
                continue;
            }
            seen.add(key);
            contrasts.add(new Contrast(truncate(item.path("title").asText(null), 200),
                    truncate(leftName, 200), truncate(leftDistinction, 1024),
                    truncate(rightName, 200), truncate(rightDistinction, 1024),
                    leftEvidence, rightEvidence));
        }
    }

    private void fillFromNotes(List<Map<String, Object>> points, List<NoteClaim> notes,
                               Set<String> seen, List<Contrast> contrasts) {
        record Candidate(int index, String section, String name, String desc,
                         List<Map<String, String>> evidence, Set<String> bigrams) {}
        record Pair(int score, String key, Candidate left, Candidate right) {}

        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < notes.size(); i++) {
            Map<String, Object> point = points.get(i);
            NoteClaim note = notes.get(i);
            String conclusion = note == null ? null : note.conclusion();
            if (!(point.get("point") instanceof String name) || conclusion == null) {
                continue;
            }
            String label = truncate(name, 200);
            String desc = truncate(conclusion.split("[。！？；]", 2)[0].strip(), 180);
            if (label.isBlank() || desc.isBlank()) {
                continue;
            }
            List<Map<String, String>> evidence = validEvidence(point);
            if (evidence.isEmpty()) {
                continue;
            }
            String section = point.get("section") instanceof String value ? value : "";
            candidates.add(new Candidate(i, section, label, desc, evidence, bigrams(name)));
        }

        List<Pair> pairs = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Candidate left = candidates.get(i);
            for (int j = i + 1; j < candidates.size(); j++) {
                Candidate right = candidates.get(j);
                String key = left.index() + ":" + right.index();
                if (seen.contains(key) || left.section().isBlank() || !left.section().equals(right.section())) {
                    continue;
                }
                int sharedBigrams = (int) left.bigrams().stream().filter(right.bigrams()::contains).count();
                pairs.add(new Pair(sharedBigrams, key, left, right));
            }
        }

        // 稳定排序使同分配对保留原考点编号顺序。
        pairs.sort(Comparator.comparingInt(Pair::score).reversed());
        for (Pair pair : pairs.subList(0, Math.min(CONTRAST_TARGET - contrasts.size(), pairs.size()))) {
            Candidate left = pair.left();
            Candidate right = pair.right();
            seen.add(pair.key());
            contrasts.add(new Contrast(truncate(left.name() + "与" + right.name() + "的区别", 200),
                    left.name(), left.desc(), right.name(), right.desc(), left.evidence(), right.evidence()));
        }
    }

    private static Set<String> bigrams(String name) {
        int[] codePoints = name.codePoints().toArray();
        Set<String> bigrams = new HashSet<>();
        for (int i = 0; i + 1 < codePoints.length; i++) {
            bigrams.add(new String(codePoints, i, 2));
        }
        return bigrams;
    }

    private static int index(JsonNode value) {
        if (value.isTextual()) {
            try {
                return Integer.parseInt(value.textValue());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : -1;
    }

    private static String truncate(String value, int limit) {
        if (value == null || value.codePointCount(0, value.length()) <= limit) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> evidenceOf(Map<String, Object> point) {
        return point.get("evidence") instanceof List<?> evidence
                ? (List<Map<String, String>>) evidence : List.of();
    }

    private List<Map<String, String>> validEvidence(Map<String, Object> point) {
        return evidenceOf(point).stream()
                .filter(item -> evidenceValidator.validate(item.get("evType"), item.get("locatorJson")).valid())
                .limit(2)
                .toList();
    }
}
