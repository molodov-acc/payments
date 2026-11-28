package com.fintech.payments.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * Продюсер настраивается в коде, а не только через yaml: нужен тот же ObjectMapper,
 * что и у REST-слоя. Иначе JsonSerializer создаёт свой маппер и, например, Instant
 * уезжает в Kafka числом, а в REST — ISO-8601 строкой. Контракт события должен быть один.
 * Остальные настройки (acks, idempotence, bootstrap) берутся из spring.kafka.producer.*,
 * а адрес брокера — из KafkaConnectionDetails (см. KafkaProducerSupport).
 */
@Configuration
public class KafkaProducerConfig {

	@Bean
	public ProducerFactory<String, Object> producerFactory(KafkaProperties kafkaProperties,
														   KafkaConnectionDetails connectionDetails,
														   ObjectMapper objectMapper) {
		var config = KafkaProducerSupport.producerProperties(kafkaProperties, connectionDetails);
		return new DefaultKafkaProducerFactory<>(config,
				new StringSerializer(),
				new JsonSerializer<>(objectMapper));
	}

	@Bean
	public KafkaTemplate<String, Object> kafkaTemplate(ProducerFactory<String, Object> producerFactory) {
		return new KafkaTemplate<>(producerFactory);
	}
}

