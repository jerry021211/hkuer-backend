package com.hkuer.hkuer.moderation;

import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ModerationConsumerConfig {
    @Bean
    public SimpleRabbitListenerContainerFactory moderationListenerFactory(ConnectionFactory connectionFactory,
            @Value("${mesh.messaging-enabled:true}") boolean messaging,
            @Value("${mesh.local-outbox:false}") boolean local,
            @Value("${mesh.moderation.concurrency:2}") int concurrency) {
        if (concurrency < 1 || concurrency > 8) throw new IllegalArgumentException("Invalid moderation concurrency");
        var factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setConcurrentConsumers(concurrency);
        factory.setMaxConcurrentConsumers(concurrency);
        factory.setPrefetchCount(1);
        // Spring AUTO acknowledges only after the listener returns; this is not broker auto-ack.
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        factory.setDefaultRequeueRejected(false);
        factory.setAutoStartup(messaging && !local);
        // No inherited immediate retry interceptor: durable task retry owns cloud failures.
        return factory;
    }
}
