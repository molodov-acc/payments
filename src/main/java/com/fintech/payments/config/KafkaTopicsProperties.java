package com.fintech.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Имена Kafka-топиков в одном месте. Значения приходят из application.yaml
 * (можно переопределить переменной окружения).
 *
 * transferInitiated     — события о созданных переводах;
 * transferInitiatedDlt  — копии сообщений, которые не удалось обработать после всех повторов.
 */
@ConfigurationProperties(prefix = "app.kafka.topics")
public record KafkaTopicsProperties(String transferInitiated, String transferInitiatedDlt) {
}
