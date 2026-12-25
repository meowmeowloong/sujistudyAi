package com.sujistudy.service;

import com.sujistudy.config.RabbitConfig;
import com.sujistudy.harness.RunMessage;
import com.sujistudy.harness.StartResult;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!desktop")
public class HarnessConsumer {

    private final HarnessOrchestrator orchestrator;

    public HarnessConsumer(HarnessOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @RabbitListener(queues = RabbitConfig.HARNESS_QUEUE)
    public void onMessage(RunMessage message) {
        StartResult result = orchestrator.processRun(message);
        if ("FAILED".equals(result.status())) {
            if ("TRANSIENT".equalsIgnoreCase(result.errorType())) {
                throw new IllegalStateException("编排瞬时失败，触发重试：" + message.runId());
            }
            throw new AmqpRejectAndDontRequeueException(
                    "编排确定性失败，直接进入死信队列：" + message.runId());
        }
    }
}
