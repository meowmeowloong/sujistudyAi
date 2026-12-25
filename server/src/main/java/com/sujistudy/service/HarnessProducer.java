package com.sujistudy.service;

import com.sujistudy.config.RabbitConfig;
import com.sujistudy.harness.RunMessage;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!desktop")
public class HarnessProducer {

    private final RabbitTemplate rabbitTemplate;

    public HarnessProducer(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void publish(RunMessage message) {
        rabbitTemplate.convertAndSend(RabbitConfig.HARNESS_EXCHANGE, RabbitConfig.HARNESS_ROUTING_KEY, message);
    }
}
