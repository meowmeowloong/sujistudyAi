package com.sujistudy.service;

import com.sujistudy.config.RabbitConfig;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!desktop")
public class PreprocessProducer {

    private final RabbitTemplate rabbitTemplate;

    public PreprocessProducer(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void publish(PreprocessMessage message) {
        rabbitTemplate.convertAndSend(RabbitConfig.PREPROCESS_EXCHANGE, RabbitConfig.PREPROCESS_ROUTING_KEY, message);
    }
}
