package com.sujistudy.service;

import com.sujistudy.harness.RunMessage;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!desktop")
public class RabbitTaskQueueGateway implements TaskQueueGateway {

    private final PreprocessProducer preprocessProducer;
    private final HarnessProducer harnessProducer;

    public RabbitTaskQueueGateway(PreprocessProducer preprocessProducer, HarnessProducer harnessProducer) {
        this.preprocessProducer = preprocessProducer;
        this.harnessProducer = harnessProducer;
    }

    @Override
    public void enqueuePreprocess(Long materialId) {
        preprocessProducer.publish(new PreprocessMessage(materialId));
    }

    @Override
    public void enqueueHarness(RunMessage message) {
        harnessProducer.publish(message);
    }
}
