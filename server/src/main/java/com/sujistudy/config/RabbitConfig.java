package com.sujistudy.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("!desktop")
public class RabbitConfig {

    public static final String HARNESS_EXCHANGE = "sujistudy.harness";
    public static final String HARNESS_QUEUE = "harness.run";
    public static final String HARNESS_ROUTING_KEY = "run";
    public static final String DLX_EXCHANGE = "sujistudy.dlx";
    public static final String DLQ_QUEUE = "harness.run.dlq";
    public static final String PREPROCESS_EXCHANGE = "sujistudy.preprocess";
    public static final String PREPROCESS_QUEUE = "material.preprocess";
    public static final String PREPROCESS_ROUTING_KEY = "prepare";
    public static final String PREPROCESS_DLQ_QUEUE = "material.preprocess.dlq";

    @Bean
    public DirectExchange harnessExchange() {
        return new DirectExchange(HARNESS_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange deadLetterExchange() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue harnessQueue() {
        return QueueBuilder.durable(HARNESS_QUEUE)
                .withArgument("x-dead-letter-exchange", DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", HARNESS_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue deadLetterQueue() {
        return QueueBuilder.durable(DLQ_QUEUE).build();
    }

    @Bean
    public Binding harnessBinding(Queue harnessQueue, DirectExchange harnessExchange) {
        return BindingBuilder.bind(harnessQueue).to(harnessExchange).with(HARNESS_ROUTING_KEY);
    }

    @Bean
    public Binding deadLetterBinding(Queue deadLetterQueue, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(HARNESS_ROUTING_KEY);
    }

    @Bean
    public DirectExchange preprocessExchange() {
        return new DirectExchange(PREPROCESS_EXCHANGE, true, false);
    }

    @Bean
    public Queue preprocessQueue() {
        return QueueBuilder.durable(PREPROCESS_QUEUE)
                .withArgument("x-dead-letter-exchange", DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", PREPROCESS_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue preprocessDeadLetterQueue() {
        return QueueBuilder.durable(PREPROCESS_DLQ_QUEUE).build();
    }

    @Bean
    public Binding preprocessBinding(Queue preprocessQueue, DirectExchange preprocessExchange) {
        return BindingBuilder.bind(preprocessQueue).to(preprocessExchange).with(PREPROCESS_ROUTING_KEY);
    }

    @Bean
    public Binding preprocessDeadLetterBinding(Queue preprocessDeadLetterQueue, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(preprocessDeadLetterQueue).to(deadLetterExchange).with(PREPROCESS_ROUTING_KEY);
    }

    @Bean
    public Jackson2JsonMessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
