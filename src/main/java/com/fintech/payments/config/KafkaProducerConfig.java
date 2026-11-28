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

	/**
	 * Шаблон outbox-relay. Публикует уже сериализованный JSON строкой, поэтому
	 * StringSerializer вместо JsonSerializer: relay не парсит событие и не зависит
	 * от доменных классов. На проводе получаются те же байты, что пишет JsonSerializer
	 * обычного шаблона (общий ObjectMapper, ISO-8601 для Instant).
	 *
	 * Имя бина используется как имя поля в OutboxRelayService — при нескольких
	 * KafkaTemplate<String, ?> в контексте это делает выбор бина однозначным.
	 */
	public static final String OUTBOX_TEMPLATE_BEAN = "outboxKafkaTemplate";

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

	/**
	 * Отдельная фабрика: значение — готовая JSON-строка из outbox.
	 * Настройки (acks=all, enable.idempotence, bootstrap) те же, что у основного
	 * продюсера: KafkaProducerSupport читает spring.kafka.producer.* и
	 * KafkaConnectionDetails (в IT — контейнер Testcontainers).
	 */
	@Bean(OUTBOX_TEMPLATE_BEAN)
	public KafkaTemplate<String, String> outboxKafkaTemplate(KafkaProperties kafkaProperties,
			KafkaConnectionDetails connectionDetails) {
		var producerFactory = new DefaultKafkaProducerFactory<>(
				KafkaProducerSupport.producerProperties(kafkaProperties, connectionDetails),
				new StringSerializer(),
				new StringSerializer());
		return new KafkaTemplate<>(producerFactory);
	}
}

