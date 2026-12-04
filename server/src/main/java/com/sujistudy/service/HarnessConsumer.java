package com.sujistudy.service;

import com.sujistudy.config.RabbitConfig;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.StartResult;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class HarnessConsumer {

    private final HarnessOrchestrator orchestrator;

    public HarnessConsumer(HarnessOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @RabbitListener(queues = RabbitConfig.HARNESS_QUEUE)
    public void onMessage(RunMessage message) {
        StartResult result = orchestrator.processRun(message);
        if ("FAILED".equals(result.status())) {
            throw new IllegalStateException("编排失败，触发重试：" + message.runId());
        }
    }
}
