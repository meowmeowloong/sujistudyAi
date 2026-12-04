package com.sujistudy.harness;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class CriticAgent implements HarnessAgent {

    private static final List<String> PLACEHOLDER_SUFFIXES = List.of(
            "（部分待确认)", "(部分待确认)", "（部分待确认）", "部分待确认");

    private static final Pattern STRIPPED = Pattern.compile(
            "[\\s，。、；：！？,.;:!?（）()\\[\\]【】「」“”\"'\\-—…]");

    private static final Set<String> PLACEHOLDER_VALUES = Set.of(
            "待确认", "无法判断", "无法确认", "暂无定论", "无结论", "略");

    @Override
    public AgentRole role() {
        return AgentRole.CRITIC;
    }

    @Override
    @SuppressWarnings("unchecked")
    public String execute(HarnessContext ctx) {
        List<ClaimBatch> batches = (List<ClaimBatch>) ctx.getState("batches");
        Integer pass = (Integer) ctx.getState("criticPass");
        int p = (pass == null ? 0 : pass) + 1;
        ctx.putState("criticPass", p);

        Map<String, String> result = new LinkedHashMap<>();
        List<ClaimBatch> updated = new ArrayList<>();
        for (ClaimBatch batch : batches) {
            boolean forced = ctx.forceFailBatch() && p == 1 && "b1".equals(batch.id());
            List<NoteClaim> claims = batch.claims();
            boolean invalid = forced || (claims != null && claims.stream().anyMatch(CriticAgent::isInvalidClaim));
            boolean placeholder = !invalid && claims != null
                    && claims.stream().anyMatch(CriticAgent::isPlaceholderClaim);
            String status = invalid ? "INVALID" : placeholder ? "PENDING_CONFIRM" : "VALID";
            result.put(batch.id(), status);
            updated.add(new ClaimBatch(batch.id(), claims, status));
        }
        ctx.putState("batches", updated);
        ctx.putState("criticResult", result);

        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize result", e);
        }
    }

    private static boolean isInvalidClaim(NoteClaim claim) {
        if (!hasEvidence(claim)) {
            return false;
        }
        String conclusion = claim.conclusion();
        if (conclusion == null || conclusion.isBlank()) {
            return true;
        }
        return conclusion.contains("证据");
    }

    private static boolean isPlaceholderClaim(NoteClaim claim) {
        return hasEvidence(claim) && isPlaceholder(claim.conclusion());
    }

    private static boolean hasEvidence(NoteClaim claim) {
        return claim.evidence() != null && !claim.evidence().isEmpty();
    }

    static boolean isPlaceholder(String conclusion) {
        if (conclusion == null) {
            return false;
        }
        String text = conclusion;
        for (String suffix : PLACEHOLDER_SUFFIXES) {
            text = text.replace(suffix, "");
        }
        text = STRIPPED.matcher(text).replaceAll("");
        return text.isEmpty() || PLACEHOLDER_VALUES.contains(text);
    }
}
