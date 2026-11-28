package com.fintech.payments.config;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;

import java.util.Map;

/**
 * Настройки продюсера: spring.kafka.producer.* плюс адрес брокера из KafkaConnectionDetails.
 *
 * Зачем это нужно. Собственный ProducerFactory не проходит через KafkaAutoConfiguration,
 * поэтому сам по себе не получает ни @ServiceConnection (Testcontainers в интеграционных
 * тестах), ни будущие service bindings. KafkaProperties знает только про yaml, а адрес
 * подключения — отдельный бин. Boot применяет его в
 * KafkaAutoConfiguration.applyKafkaConnectionDetailsForProducer; здесь делаем то же самое
 * для своих фабрик.
 *
 * Симптом, если этого не сделать: в IT продюсер пишет в localhost:9092 (локальный compose),
 * а консьюмер слушает брокер в контейнере — события «теряются», тест висит до таймаута.
 */
final class KafkaProducerSupport {

	private KafkaProducerSupport() {
	}

	static Map<String, Object> producerProperties(KafkaProperties kafkaProperties,
			KafkaConnectionDetails connectionDetails) {

		var config = kafkaProperties.buildProducerProperties();

		var producer = connectionDetails.getProducer();
		config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, producer.getBootstrapServers());
		if (producer.getSecurityProtocol() != null) {
			config.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, producer.getSecurityProtocol());
		}
		return config;
	}
}
