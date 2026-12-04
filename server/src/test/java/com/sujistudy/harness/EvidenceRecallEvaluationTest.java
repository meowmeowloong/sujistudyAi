package com.sujistudy.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class EvidenceRecallEvaluationTest {

    private static final int TOP_K = 5;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void measuresRecallAndPrecisionOnAnnotatedCorpus() throws Exception {
        JsonNode root;
        try (InputStream in = getClass().getResourceAsStream("/eval/evidence-recall.json")) {
            assertThat(in).as("评测资源 /eval/evidence-recall.json").isNotNull();
            root = objectMapper.readTree(in);
        }

        List<Map<String, String>> evidence = new ArrayList<>();
        for (JsonNode item : root.path("corpus")) {
            Map<String, String> entry = new HashMap<>();
            entry.put("evType", item.path("evType").asText());
            entry.put("materialId", item.path("materialId").asText());
            entry.put("locatorJson", item.path("locatorJson").asText());
            entry.put("snippet", item.path("snippet").asText());
            evidence.add(entry);
        }
        Set<Integer> questionIndexes = AlignerAgent.questionIndexes(evidence);

        List<QueryResult> results = new ArrayList<>();
        for (JsonNode query : root.path("queries")) {
            String id = query.path("id").asText();
            String point = query.path("point").asText();
            Set<Integer> relevant = new LinkedHashSet<>();
            for (JsonNode index : query.path("relevant")) {
                relevant.add(index.intValue());
            }
            List<Integer> top5 = new ArrayList<>();
            for (AlignerAgent.Candidate candidate
                    : AlignerAgent.retrieve(point, evidence, questionIndexes)) {
                if (top5.size() == TOP_K) {
                    break;
                }
                top5.add(candidate.index());
            }
            results.add(new QueryResult(id, point, top5, relevant));
        }

        printTable(results);

        double recallAt5 = results.stream().filter(QueryResult::recallAt5).count() / (double) results.size();
        double top1 = results.stream().filter(QueryResult::top1).count() / (double) results.size();
        double precisionAt5 = results.stream()
                .mapToDouble(result -> result.hitCount() / (double) TOP_K)
                .average().orElse(0);
        System.out.printf(Locale.ROOT, "%n**汇总**：总数 %d，recall@5 %.4f，top1 %.4f，precision@5 %.4f%n",
                results.size(), recallAt5, top1, precisionAt5);

        int[][] materials = {{31, 0, 4}, {45, 5, 9}, {34, 10, 49}};
        for (int[] material : materials) {
            int materialId = material[0];
            int from = material[1];
            int to = material[2];
            List<QueryResult> scoped = new ArrayList<>();
            for (QueryResult result : results) {
                boolean hasRelevant = result.relevant().stream()
                        .anyMatch(index -> index >= from && index <= to);
                if (hasRelevant) {
                    scoped.add(result);
                }
            }
            double materialRecall = scoped.stream()
                    .filter(result -> result.recallAt5In(from, to)).count() / (double) scoped.size();
            double materialTop1 = scoped.stream()
                    .filter(result -> result.top1In(from, to)).count() / (double) scoped.size();
            System.out.printf(Locale.ROOT, "- 材料 %d（下标 %d-%d）：查询 %d 条，recall@5 %.4f，top1 %.4f%n",
                    materialId, from, to, scoped.size(), materialRecall, materialTop1);
            assertThat(materialRecall).as("材料 %d recall@5", materialId).isEqualTo(1.0);
            if (materialId == 45) {
                assertThat(materialTop1).as("材料 45 top1").isGreaterThanOrEqualTo(0.70);
            }
        }

        assertThat(evidence).hasSize(50);
        assertThat(results).hasSize(30);
        assertThat(recallAt5).as("全部查询 recall@5").isEqualTo(1.0);
        assertThat(top1).as("全部查询 top1").isGreaterThanOrEqualTo(0.96);
        assertThat(precisionAt5).as("全部查询 precision@5").isGreaterThanOrEqualTo(0.29);
    }

    private static void printTable(List<QueryResult> results) {
        System.out.println();
        System.out.println("| 查询 | 考点 | Top5 下标 | 标注下标 | top1 | recall@5 |");
        System.out.println("| --- | --- | --- | --- | --- | --- |");
        for (QueryResult result : results) {
            System.out.printf(Locale.ROOT, "| %s | %s | %s | %s | %s | %s |%n",
                    result.id(),
                    result.point().replace("|", "\\|"),
                    result.top5(),
                    result.relevant(),
                    result.top1() ? "1" : "0",
                    result.recallAt5() ? "1" : "0");
        }
    }

    private record QueryResult(String id, String point, List<Integer> top5, Set<Integer> relevant) {

        boolean recallAt5() {
            return top5.stream().anyMatch(relevant::contains);
        }

        boolean recallAt5In(int from, int to) {
            return top5.stream().anyMatch(index -> index >= from && index <= to && relevant.contains(index));
        }

        boolean top1() {
            return !top5.isEmpty() && relevant.contains(top5.get(0));
        }

        boolean top1In(int from, int to) {
            if (top5.isEmpty()) {
                return false;
            }
            int first = top5.get(0);
            return first >= from && first <= to && relevant.contains(first);
        }

        int hitCount() {
            return (int) top5.stream().filter(relevant::contains).count();
        }
    }
}
