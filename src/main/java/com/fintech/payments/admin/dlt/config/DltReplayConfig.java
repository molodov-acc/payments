package com.fintech.payments.admin.dlt.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Регистрирует {@link DltReplayProperties}: record с @ConfigurationProperties
 * не является компонентом, и без @EnableConfigurationProperties бин просто не появится —
 * приложение упадёт на первом же запросе к replay с «no qualifying bean».
 *
 * Почему отдельный класс, а не @EnableConfigurationProperties на KafkaTopicsConfig:
 * срез admin/dlt не должен зависеть от конфигурации основного Kafka-потока.
 */
@Configuration
@EnableConfigurationProperties(DltReplayProperties.class)
public class DltReplayConfig {
}
