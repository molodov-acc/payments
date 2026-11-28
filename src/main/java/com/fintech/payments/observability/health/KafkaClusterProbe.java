package com.fintech.payments.observability.health;

/**
 * Проверка доступности Kafka-кластера для readiness-пробы.
 *
 * Интерфейс существует ради юнит-тестируемости индикатора: сценарий
 * «брокер недоступен» проверяется без поднятия Kafka, а реальная реализация
 * (AdminClient) покрывается интеграционным тестом на Testcontainers.
 */
public interface KafkaClusterProbe {

	/**
	 * @return число узлов кластера
	 * @throws RuntimeException если кластер недоступен или не ответил за таймаут
	 */
	int nodes();
}
