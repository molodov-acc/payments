package com.fintech.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Имена Kafka-топиков в одном месте. Значения приходят из application.yaml
 * (можно переопределить переменной окружения).
 */
@ConfigurationProperties(prefix = "app.kafka.topics")
public record KafkaTopicsProperties(String transferInitiated) {
}
