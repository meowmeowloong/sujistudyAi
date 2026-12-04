package com.sujistudy.harness;

public interface HarnessAgent {
    AgentRole role();

    String execute(HarnessContext ctx);
}
