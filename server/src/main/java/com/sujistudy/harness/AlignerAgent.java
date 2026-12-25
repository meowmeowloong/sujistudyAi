package com.sujistudy.harness;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.llm.LlmSupport;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class AlignerAgent implements HarnessAgent {
    private static final String SENTENCE_ENDS = "。！？；\n";
    private static final String LEADING_PUNCTUATION = "，、）),；。！？：:";

    private final LlmSupport llmSupport;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AlignerAgent(LlmSupport llmSupport) {
        this.llmSupport = llmSupport;
    }

    @Override
    public AgentRole role() {
        return AgentRole.ALIGNER;
    }

    @Override
    @SuppressWarnings("unchecked")
    public String execute(HarnessContext ctx) {
        List<Map<String, String>> outline = (List<Map<String, String>>) ctx.getState("outline");
        List<Map<String, String>> evidence = (List<Map<String, String>>) ctx.getState("evidence");
        if (outline == null) {
            throw new IllegalStateException("缺少大纲");
        }
        evidence = evidence == null ? List.of() : evidence;

        Set<Integer> questionIndexes = questionIndexes(evidence);

        List<Map<String, Object>> aligned = new ArrayList<>();
        for (int start = 0; start < outline.size(); start += 10) {
            List<Map<String, String>> batch = outline.subList(start, Math.min(start + 10, outline.size()));
            alignBatch(batch, start, evidence, questionIndexes, aligned);
        }
        ctx.putState("aligned", aligned);
        try {
            return objectMapper.writeValueAsString(aligned);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize aligned", e);
        }
    }

    static Set<Integer> questionIndexes(List<Map<String, String>> evidence) {
        Set<Integer> questionIndexes = new HashSet<>();
        for (int i = 0; i < evidence.size(); i++) {
            String type = Objects.toString(evidence.get(i).get("evType"), "");
            if (type.equals("QUIZ") || type.equals("PAST_EXAM") || type.equals("ASSIGNMENT")) {
                questionIndexes.add(i);
            }
        }
        return questionIndexes;
    }

    private void alignBatch(List<Map<String, String>> batch, int start, List<Map<String, String>> evidence,
                            Set<Integer> questionIndexes, List<Map<String, Object>> aligned) {
        StringBuilder prompt = new StringBuilder(
                "为每个考点从它自己的候选中选择最多 2 条真正能支撑该考点的证据，宁缺毋滥。"
                        + "只提到关键词或上下文残缺的候选一律不选。"
                        + "真题、Quiz、作业的题干本身就是可用证据。题干与考点直接对应时应选中，即使没有展开解释。"
                        + "没有合适的证据时，evidenceIndexes 返回空数组。"
                        + "请给出每个考点的结果。index 和 evidenceIndexes 分别填写 P 和 E 后面的整数。"
                        + "只输出严格 JSON，不要解释或代码块：{\"alignments\":[{\"index\":0,\"evidenceIndexes\":[2,5]}]}。\n");
        List<List<Candidate>> candidatesByPoint = new ArrayList<>();
        for (int i = 0; i < batch.size(); i++) {
            String point = batch.get(i).get("point");
            List<Candidate> candidates = retrieve(point, evidence, questionIndexes);
            candidatesByPoint.add(candidates);
            prompt.append("P").append(start + i).append(": ").append(point).append('\n');
            for (Candidate candidate : candidates) {
                prompt.append("E").append(candidate.index()).append(": ")
                        .append(candidate.snippet()).append('\n');
            }
        }

        JsonNode root = llmSupport.completeJson(prompt.toString());
        Map<Integer, List<Candidate>> byIndex = new HashMap<>();
        for (JsonNode alignment : root.path("alignments")) {
            JsonNode pointIndex = alignment.path("index");
            if (!pointIndex.isIntegralNumber() || !pointIndex.canConvertToInt()) {
                continue;
            }
            int pIndex = pointIndex.intValue();
            JsonNode evidenceIndexes = alignment.path("evidenceIndexes");
            if (pIndex < start || pIndex >= start + batch.size() || !evidenceIndexes.isArray()) {
                continue;
            }
            List<Candidate> candidates = candidatesByPoint.get(pIndex - start);
            List<Candidate> selected = new ArrayList<>(2);
            for (JsonNode index : evidenceIndexes) {
                if (!index.isIntegralNumber() || !index.canConvertToInt()) {
                    continue;
                }
                int value = index.intValue();
                Candidate match = candidates.stream().filter(candidate -> candidate.index() == value)
                        .findFirst().orElse(null);
                if (match != null && !selected.contains(match)) {
                    selected.add(match);
                    if (selected.size() == 2) {
                        break;
                    }
                }
            }
            byIndex.putIfAbsent(pIndex, selected);
        }

        for (int i = 0; i < batch.size(); i++) {
            Map<String, String> entry = batch.get(i);
            List<Candidate> candidates = candidatesByPoint.get(i);
            List<Candidate> selected = byIndex.get(start + i);
            if (selected == null) {
                selected = candidates.isEmpty() ? List.of() : List.of(candidates.get(0));
            }
            List<Map<String, String>> matches = new ArrayList<>(selected.size());
            for (Candidate candidate : selected) {
                Map<String, String> match = new HashMap<>(evidence.get(candidate.index()));
                match.put("snippet", candidate.snippet());
                matches.add(match);
            }
            aligned.add(Map.of("section", entry.get("section"), "point", entry.get("point"), "evidence", matches));
        }
    }

    static List<Candidate> retrieve(String point, List<Map<String, String>> evidence,
                                    Set<Integer> questionIndexes) {
        List<Candidate> ranked = new ArrayList<>();
        for (int i = 0; i < evidence.size(); i++) {
            Candidate candidate = overlap(i, point, Objects.toString(evidence.get(i).get("snippet"), ""),
                    questionIndexes.contains(i));
            if (!candidate.snippet().isBlank()) {
                ranked.add(candidate);
            }
        }
        ranked.sort(Comparator.comparingDouble(Candidate::rankScore).reversed()
                .thenComparingInt(Candidate::index));
        List<Candidate> candidates = new ArrayList<>(ranked.subList(0, Math.min(5, ranked.size())));
        Set<Integer> includedIndexes = new HashSet<>();
        Set<String> includedMaterials = new HashSet<>();
        for (Candidate candidate : candidates) {
            includedIndexes.add(candidate.index());
            String matId = Objects.toString(evidence.get(candidate.index()).get("materialId"), "");
            if (!matId.isBlank()) {
                includedMaterials.add(matId);
            }
        }
        if (includedMaterials.size() <= 1 && candidates.size() >= 5) {
            int addedCrossMaterial = 0;
            for (Candidate candidate : ranked) {
                if (candidate.score() <= 0 || includedIndexes.contains(candidate.index())) {
                    continue;
                }
                String matId = Objects.toString(evidence.get(candidate.index()).get("materialId"), "");
                if (!matId.isBlank() && includedMaterials.add(matId)) {
                    candidates.add(candidate);
                    includedIndexes.add(candidate.index());
                    addedCrossMaterial++;
                    if (addedCrossMaterial == 2) {
                        break;
                    }
                }
            }
        }
        if (!questionIndexes.isEmpty()
                && candidates.stream().noneMatch(candidate -> questionIndexes.contains(candidate.index()))) {
            ranked.stream()
                    .filter(candidate -> questionIndexes.contains(candidate.index())
                            && !includedIndexes.contains(candidate.index()))
                    .limit(2)
                    .forEachOrdered(candidate -> {
                        candidates.add(candidate);
                        includedIndexes.add(candidate.index());
                    });
        }
        return candidates;
    }

    private static Candidate overlap(int index, String point, String snippet, boolean question) {
        int hits = 0;
        int firstMatch = -1;
        for (int i = 0; i + 1 < point.length(); i++) {
            int match = snippet.indexOf(point.substring(i, i + 2));
            if (match >= 0) {
                hits++;
                firstMatch = firstMatch < 0 ? match : Math.min(firstMatch, match);
            }
        }
        double rankScore = hits == 0 || snippet.isEmpty() ? 0.0 : hits / Math.log1p(snippet.length());
        return new Candidate(index, hits, rankScore, sentenceWindow(snippet, firstMatch, question));
    }

    private static String sentenceWindow(String text, int firstMatch, boolean question) {
        int start = 0;
        if (!question) {
            start = Math.max(0, firstMatch - 40);
            for (int i = firstMatch - 1; i >= 0; i--) {
                if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                    start = i + 1;
                    break;
                }
            }
            while (start < text.length() && (Character.isWhitespace(text.charAt(start))
                    || LEADING_PUNCTUATION.indexOf(text.charAt(start)) >= 0)) {
                start++;
            }
        }

        int limit = Math.min(start + (question ? 300 : 260), text.length());
        for (int i = limit - 1; i > start; i--) {
            if (SENTENCE_ENDS.indexOf(text.charAt(i)) >= 0) {
                String sentence = text.substring(start, i + 1).stripTrailing();
                if (!sentence.isBlank()) {
                    return sentence;
                }
            }
        }

        String window = text.substring(start, limit).stripTrailing();
        if (!question) {
            int open = Math.max(window.lastIndexOf('（'), window.lastIndexOf('('));
            int close = Math.max(window.lastIndexOf('）'), window.lastIndexOf(')'));
            if (open > close && !window.substring(0, open).isBlank()) {
                return window.substring(0, open).stripTrailing();
            }
        }
        return window;
    }

    record Candidate(int index, int score, double rankScore, String snippet) {
    }
}
