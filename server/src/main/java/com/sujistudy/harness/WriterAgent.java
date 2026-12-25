package com.sujistudy.harness;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.llm.LlmTraceCollector;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

@Component
public class WriterAgent implements HarnessAgent {
    private static final int BATCH_SIZE = 8;
    private static final int MAX_CONCURRENCY = 2;

    private final LlmSupport llmSupport;

    public WriterAgent(LlmSupport llmSupport) {
        this.llmSupport = llmSupport;
    }

    @Override
    public AgentRole role() {
        return AgentRole.WRITER;
    }

    @Override
    @SuppressWarnings("unchecked")
    public String execute(HarnessContext ctx) {
        List<Map<String, Object>> aligned = (List<Map<String, Object>>) ctx.getState("aligned");
        if (aligned == null || aligned.isEmpty()) {
            throw new IllegalStateException("缺少对齐结果");
        }
        List<ClaimBatch> batches = (List<ClaimBatch>) ctx.getState("batches");
        List<String> pending = (List<String>) ctx.getState("pendingRewrite");
        if (batches == null) {
            List<List<Map<String, Object>>> chunks = new ArrayList<>();
            for (int start = 0; start < aligned.size(); start += BATCH_SIZE) {
                chunks.add(aligned.subList(start, Math.min(start + BATCH_SIZE, aligned.size())));
            }
            List<List<NoteClaim>> generated = generateChunks(chunks, false);
            batches = new ArrayList<>(chunks.size());
            for (int i = 0; i < generated.size(); i++) {
                batches.add(new ClaimBatch("b" + (i + 1), generated.get(i), "PENDING"));
            }
        } else if (pending != null && !pending.isEmpty()) {
            List<ClaimBatch> updated = new ArrayList<>();
            for (ClaimBatch batch : batches) {
                if (pending.contains(batch.id())) {
                    updated.add(new ClaimBatch(batch.id(), generate(toGroup(batch.claims()), true), "REWRITTEN"));
                } else {
                    updated.add(batch);
                }
            }
            batches = updated;
        }
        ctx.putState("batches", batches);

        try {
            return new ObjectMapper().writeValueAsString(batches);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize batches", e);
        }
    }

    private List<List<NoteClaim>> generateChunks(List<List<Map<String, Object>>> chunks, boolean rewrite) {
        if (chunks.size() <= 1) {
            List<List<NoteClaim>> single = new ArrayList<>(chunks.size());
            for (List<Map<String, Object>> chunk : chunks) {
                single.add(generate(chunk, rewrite));
            }
            return single;
        }
        Long userId = UserContext.current();
        boolean ownKeyRequired = UserContext.requiresOwnKey();
        LlmTraceCollector trace = LlmTraceCollector.current();
        int threads = Math.min(MAX_CONCURRENCY, chunks.size());
        ExecutorService executor = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "writer-batch");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<CompletableFuture<List<NoteClaim>>> futures = new ArrayList<>(chunks.size());
            for (List<Map<String, Object>> chunk : chunks) {
                futures.add(CompletableFuture.supplyAsync(
                        () -> withPropagatedContext(userId, ownKeyRequired, trace, () -> generate(chunk, rewrite)),
                        executor));
            }
            List<List<NoteClaim>> results = new ArrayList<>(chunks.size());
            for (CompletableFuture<List<NoteClaim>> future : futures) {
                results.add(join(future));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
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

    @SuppressWarnings("unchecked")
    private List<NoteClaim> generate(List<Map<String, Object>> group, boolean rewrite) {
        StringBuilder prompt = new StringBuilder(
                "你是复习笔记撰写者。每个结论的第一句以考点术语开头，用 2 到 3 句陈述句写清定义或机制，再写成立条件或区别。"
                        + "考点名含「对比」「比较」「区别」「关系」时，结论要分别写出两侧各一句，不能只写一侧。"
                        + "只依据给出的证据，必须使用其中出现的具体术语、参数或数字。"
                        + "禁止用「证据」「定义：」「描述」等占位词开头，结论中不要出现「证据」二字或空泛套话。"
                        + "确实缺少信息时，写出能确认的内容，只在句末加「（部分待确认)」，不要使用其他退让措辞。"
                        + (rewrite ? "上一轮未通过质检，请更严谨地紧扣证据重写结论。" : "")
                        + "只输出严格 JSON，不要代码块：{\"notes\":[{\"point\":\"考点原文\",\"conclusion\":\"结论\"}]}，"
                        + "notes 数组顺序与考点顺序一致。\n");
        for (Map<String, Object> entry : group) {
            prompt.append("考点: ").append(Objects.toString(entry.get("point"), "")).append("\n证据:\n");
            List<Map<String, String>> evidence = (List<Map<String, String>>) entry.getOrDefault("evidence", List.of());
            if (evidence.isEmpty()) {
                prompt.append("- 无\n");
            }
            for (Map<String, String> item : evidence.subList(0, Math.min(3, evidence.size()))) {
                String snippet = Objects.toString(item.get("snippet"), "");
                prompt.append("- ").append(snippet, 0, Math.min(300, snippet.length())).append('\n');
            }
        }

        JsonNode root = llmSupport.completeJson(prompt.toString());
        JsonNode notes = root.path("notes");
        boolean pairByIndex = notes.isArray() && notes.size() == group.size();
        Map<String, String> byPoint = new LinkedHashMap<>();
        if (!pairByIndex) {
            for (JsonNode note : notes) {
                byPoint.put(note.path("point").asText(""), note.path("conclusion").asText(""));
            }
        }

        List<NoteClaim> claims = new ArrayList<>();
        for (int i = 0; i < group.size(); i++) {
            Map<String, Object> entry = group.get(i);
            String section = Objects.toString(entry.get("section"), "");
            String point = Objects.toString(entry.get("point"), "");
            List<Map<String, String>> evidence = (List<Map<String, String>>) entry.getOrDefault("evidence", List.of());
            String conclusion = pairByIndex ? notes.get(i).path("conclusion").asText("") : byPoint.getOrDefault(point, "");
            claims.add(new NoteClaim(section, point, conclusion, evidence));
        }
        return claims;
    }

    private List<Map<String, Object>> toGroup(List<NoteClaim> claims) {
        List<Map<String, Object>> group = new ArrayList<>();
        for (NoteClaim claim : claims) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("section", claim.section());
            entry.put("point", claim.point());
            entry.put("evidence", claim.evidence());
            group.add(entry);
        }
        return group;
    }
}
