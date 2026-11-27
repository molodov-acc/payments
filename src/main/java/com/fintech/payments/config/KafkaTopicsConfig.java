package com.fintech.payments.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Топики создаются приложением при старте (KafkaAdmin подхватывает NewTopic-бины).
 * В брокере auto-create выключен, поэтому без этого бина продюсер писал бы в никуда.
 */
@Configuration
@EnableConfigurationProperties(KafkaTopicsProperties.class)
public class KafkaTopicsConfig {

	@Bean
	public NewTopic transferInitiatedTopic(KafkaTopicsProperties topics) {
		return TopicBuilder.name(topics.transferInitiated())
				.partitions(3)
				.replicas(1)
				.build();
	}

	/**
	 * То же число партиций, что у исходного топика: ключ DLT-записи — transferId,
	 * поэтому продюсер отправит копию в ту же по номеру партицию, что и оригинал.
	 * Порядок событий одного перевода сохраняется и в DLT.
	 */
	@Bean
	public NewTopic transferInitiatedDltTopic(KafkaTopicsProperties topics) {
		return TopicBuilder.name(topics.transferInitiatedDlt())
				.partitions(3)
				.replicas(1)
				.build();
	}
}
