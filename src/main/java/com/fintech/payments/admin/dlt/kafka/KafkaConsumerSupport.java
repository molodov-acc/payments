package com.fintech.payments.admin.dlt.kafka;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;

import java.util.Map;

/**
 * Настройки «сырого» KafkaConsumer для чтения DLT — по тому же принципу, что
 * {@code KafkaProducerSupport} для продюсеров DLT.
 *
 * Три отличия от основного консьюмера антифрода (spring.kafka.consumer.*):
 *   1) адрес брокера берётся из KafkaConnectionDetails, иначе в интеграционных тестах
 *      replay читал бы локальный compose вместо контейнера Testcontainers;
 *   2) value-десериализатор — ByteArrayDeserializer: DLT-запись нельзя разбирать
 *      до проверки, а битый payload вообще не парсится;
 *   3) своя группа и выключенный auto-commit: replay не должен «съедать» записи,
 *      он должен уметь прочитать их ещё раз после исправления бага.
 *
 * spring.* ключи из yaml (spring.deserializer.*, spring.json.*) относятся к
 * ErrorHandlingDeserializer и здесь не нужны — Kafka ругается на них warning'ами,
 * поэтому убираем.
 */
final class KafkaConsumerSupport {

	static final String SERIALIZER_PROPERTY_PREFIX_SPRING = "spring.deserializer.";
	static final String SERIALIZER_PROPERTY_PREFIX_JSON = "spring.json.";

	private KafkaConsumerSupport() {
	}

	static Map<String, Object> consumerProperties(KafkaProperties kafkaProperties,
			KafkaConnectionDetails connectionDetails, String groupId) {

		var config = kafkaProperties.buildConsumerProperties();

		var consumer = connectionDetails.getConsumer();
		config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, consumer.getBootstrapServers());
		if (consumer.getSecurityProtocol() != null) {
			config.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, consumer.getSecurityProtocol());
		}

		config.keySet().removeIf(key -> key.startsWith(SERIALIZER_PROPERTY_PREFIX_SPRING)
				|| key.startsWith(SERIALIZER_PROPERTY_PREFIX_JSON));

		config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
		config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);

		// group.instance.id из yaml занят основным консьюмером: с тем же значением
		// второй клиент выбил бы первого из группы.
		config.remove(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG);
		config.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
		config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
		// group-id здесь формальность (мы делаем assign), но Kafka требует его всегда.
		// earliest — потому что auto-offset-reset влияет на seekToBeginning при assign.
		config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		return config;
	}
}
