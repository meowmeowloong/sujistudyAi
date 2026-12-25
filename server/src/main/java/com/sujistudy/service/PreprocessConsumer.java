package com.sujistudy.service;

import com.sujistudy.config.RabbitConfig;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!desktop")
public class PreprocessConsumer {

    private final MaterialPreprocessService preprocessService;

    public PreprocessConsumer(MaterialPreprocessService preprocessService) {
        this.preprocessService = preprocessService;
    }

    @RabbitListener(queues = RabbitConfig.PREPROCESS_QUEUE)
    public void onMessage(PreprocessMessage message) {
        preprocessService.process(message.materialId());
    }
}
