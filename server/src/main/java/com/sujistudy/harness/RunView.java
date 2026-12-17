package com.sujistudy.harness;

import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;

import java.util.List;

public record RunView(HarnessRun run, List<AgentRun> steps, int totalTokenUsage,
                      int tokenSoftBudget, boolean tokenSoftBudgetExceeded) {

    public static final int DEFAULT_TOKEN_SOFT_BUDGET = 200_000;

    public RunView(HarnessRun run, List<AgentRun> steps) {
        this(run, steps, sumTokens(steps), DEFAULT_TOKEN_SOFT_BUDGET,
                sumTokens(steps) > DEFAULT_TOKEN_SOFT_BUDGET);
    }

    public static int sumTokens(List<AgentRun> steps) {
        if (steps == null) {
            return 0;
        }
        return steps.stream()
                .filter(step -> step != null && step.getTokenUsage() != null)
                .mapToInt(AgentRun::getTokenUsage)
                .sum();
    }
}
