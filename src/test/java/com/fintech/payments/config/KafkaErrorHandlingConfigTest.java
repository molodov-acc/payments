package com.fintech.payments.config;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOffExecution;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaErrorHandlingConfigTest {

	private final KafkaErrorHandlingConfig config = new KafkaErrorHandlingConfig();

	@Test
	void buildsExponentialBackOffWithOneTwoFourSecondPauses() {
		var backOff = config.kafkaRetryBackOff(new KafkaRetryProperties(3, Duration.ofSeconds(1), 2.0));

		var execution = backOff.start();

		// ExponentialBackOffWithMaxRetries(3) считает maxElapsedTime как сумму
		// интервалов (1000 + 2000 + 4000), поэтому после третьего повтора — STOP.
		assertThat(execution.nextBackOff()).isEqualTo(1_000L);
		assertThat(execution.nextBackOff()).isEqualTo(2_000L);
		assertThat(execution.nextBackOff()).isEqualTo(4_000L);
		assertThat(execution.nextBackOff()).isEqualTo(BackOffExecution.STOP);
	}

	@Test
	void routesFailedRecordToDltTopicOnAnyPartition() {
		var resolver = new DltDestinationResolver("transfer.initiated.DLT");

		var destination = resolver.apply(
				new ConsumerRecord<>("transfer.initiated", 2, 10L, "key", new Object()),
				new IllegalStateException("boom"));

		// Партиция -1: продюсер выберет её по ключу (transferId), как и в исходном топике.
		assertThat(destination).isEqualTo(new TopicPartition("transfer.initiated.DLT", -1));
	}
}
