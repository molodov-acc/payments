package com.fintech.payments.fraud.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Регистрирует FraudRuleProperties и включает валидацию порогов при старте:
 * несогласованные настройки (review >= reject) роняют приложение сразу,
 * а не превращаются в некорректные решения на проде.
 */
@Configuration
@EnableConfigurationProperties(FraudRuleProperties.class)
public class FraudConfig {
}
