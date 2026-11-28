package com.fintech.payments.config;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.testcontainers.kafka.KafkaContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DLT внутри живого Spring-контекста.
 *
 * Отличие от KafkaRetryDltIntegrationTest (шаг 8) — тот собирает CommonErrorHandler
 * руками без Spring и проверяет паузы/ретраи. Здесь проверяется сквозная связка:
 * @KafkaListener -> исключение в сервисе -> recoverer -> запись в transfer.initiated.DLT
 * с DLT-заголовками, и что партиция после этого продолжает обрабатываться.
 *
 * "Ядовитое" событие — валидный JSON о несуществующем переводе: ResourceNotFoundException
 * объявлен not-retryable (повторять бессмысленно), поэтому в DLT он уходит сразу,
 * без ожидания 1s -> 2s -> 4s.
 */
class KafkaDltFlowIT extends AbstractIntegrationTest {

	private static final Duration SEND_TIMEOUT_MS = Duration.ofSeconds(10);

	@Autowired
	private KafkaTemplate<String, Object> kafkaTemplate;

	@Autowired
	private KafkaTopicsProperties topics;

	@Autowired
	private KafkaContainer kafkaContainer;

	@Test
	void unknownTransferEventGoesToDltAndPartitionKeepsProcessing() throws Exception {
		var unknownTransferId = UUID.randomUUID();
		var poison = new TransferInitiatedEvent(unknownTransferId, UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("10.00"), "RUB", Instant.now());

		kafkaTemplate.send(topics.transferInitiated(), unknownTransferId.toString(), poison)
				.get(SEND_TIMEOUT_MS.toMillis(), TimeUnit.MILLISECONDS);

		var dltRecord = awaitDltRecord(unknownTransferId.toString());
		assertThat(dltHeader(dltRecord, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(topics.transferInitiated());
		// @KafkaListener оборачивает исключение сервиса в ListenerExecutionFailedException,
		// поэтому по заголовку fqcn видно обёртку, а исходная причина лежит в стектрейсе.
		assertThat(dltHeader(dltRecord, KafkaHeaders.DLT_EXCEPTION_FQCN))
				.isEqualTo(ListenerExecutionFailedException.class.getName());
		assertThat(dltHeader(dltRecord, KafkaHeaders.DLT_EXCEPTION_STACKTRACE))
				.contains(ResourceNotFoundException.class.getName());

		// Партиция не заблокирована: следующее, уже нормальное событие обработано.
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var transferId = createTransfer(from, to, "100.00", newIdempotencyKey());
		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
	}

	/**
	 * Отдельная группа и earliest: DLT-топик уже может содержать записи прошлых
	 * прогонов внутри того же контейнера, поэтому ищем запись по ключу (transferId),
	 * а не "первую попавшуюся".
	 */
	private ConsumerRecord<String, byte[]> awaitDltRecord(String expectedKey) {
		var props = KafkaTestUtils.consumerProps(
				kafkaContainer.getBootstrapServers(), "dlt-it-" + UUID.randomUUID(), "false");
		props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

		var consumerFactory = new DefaultKafkaConsumerFactory<String, byte[]>(
				props, new StringDeserializer(), new ByteArrayDeserializer());

		var found = new AtomicReference<ConsumerRecord<String, byte[]>>();
		try (var consumer = consumerFactory.createConsumer()) {
			consumer.subscribe(List.of(topics.transferInitiatedDlt()));
			await().atMost(ASYNC_TIMEOUT)
					.pollInterval(POLL_INTERVAL)
					.until(() -> {
						for (var record : KafkaTestUtils.getRecords(consumer, Duration.ofMillis(200))) {
							if (expectedKey.equals(record.key())) {
								found.set(record);
								return true;
							}
						}
						return false;
					});
		}
		return found.get();
	}

	private static String dltHeader(ConsumerRecord<?, ?> record, String name) {
		var header = record.headers().lastHeader(name);
		return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
	}
}
