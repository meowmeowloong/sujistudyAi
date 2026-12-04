package com.sujistudy.harness;

import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;

import java.util.List;

public record RunView(HarnessRun run, List<AgentRun> steps) {}
