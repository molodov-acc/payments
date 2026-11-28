package com.fintech.payments.outbox.relay;

import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.outbox.domain.OutboxMessage;
import com.fintech.payments.outbox.domain.OutboxStatus;
import com.fintech.payments.outbox.repository.OutboxMessageRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Релей без Spring и без брокера: проверяются решения, которые принимает код
 * после ответа Kafka, — пометить строку, назначить backoff или припарковать её.
 *
 * KafkaTemplate замокан, но поведение будущего (.get) настоящее:
 * - completedFuture — успешная публикация;
 * - failedFuture — отказ брокера (ExecutionException внутри .get);
 * - замоканный CompletableFuture с InterruptedException — остановка приложения.
 */
@ExtendWith(MockitoExtension.class)
class OutboxRelayServiceTest {

	private static final String TOPIC = "transfer.initiated";
	private static final int BATCH_SIZE = 50;

	@Mock
	private OutboxMessageRepository outboxMessageRepository;

	@Mock
	private KafkaTemplate<String, String> outboxKafkaTemplate;

	private SimpleMeterRegistry registry;
	private OutboxRelayService service;

	@BeforeEach
	void setUp() {
		registry = new SimpleMeterRegistry();
		service = new OutboxRelayService(outboxMessageRepository, outboxKafkaTemplate,
				properties(3), new PaymentsMetrics(registry));
	}

	@Test
	void publishesEveryPendingMessageAndMarksItPublished() {
		var first = message();
		var second = message();
		when(outboxMessageRepository.lockPendingBatch(BATCH_SIZE)).thenReturn(List.of(first, second));
		when(outboxKafkaTemplate.send(anyString(), anyString(), anyString()))
				.thenReturn(CompletableFuture.completedFuture(null));

		var result = service.relayPending();

		assertThat(result).isEqualTo(new OutboxRelayService.RelayResult(2, 2, 0, 0));
		assertThat(first.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
		assertThat(second.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
		assertThat(first.getPublishedAt()).isNotNull();
		assertThat(counter("published")).isEqualTo(2.0);
	}

	@Test
	void brokerFailureKeepsMessagePendingWithBackoff() {
		var message = message();
		when(outboxMessageRepository.lockPendingBatch(BATCH_SIZE)).thenReturn(List.of(message));
		when(outboxKafkaTemplate.send(anyString(), anyString(), anyString()))
				.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

		var result = service.relayPending();

		assertThat(result).isEqualTo(new OutboxRelayService.RelayResult(1, 0, 1, 0));
		assertThat(message.getStatus()).isEqualTo(OutboxStatus.NEW);
		assertThat(message.getAttempts()).isEqualTo(1);
		// last_error показывает причину отказа брокера, а не обёртку ExecutionException.
		assertThat(message.getLastError()).isEqualTo("broker down");
		assertThat(message.getNextAttemptAt()).isAfter(Instant.now());
		assertThat(counter("retried")).isEqualTo(1.0);
	}

	@Test
	void messageIsParkedAsFailedWhenAttemptsAreExhausted() {
		var message = message();
		message.registerFailure("first", Instant.now(), 3);
		message.registerFailure("second", Instant.now(), 3);
		when(outboxMessageRepository.lockPendingBatch(BATCH_SIZE)).thenReturn(List.of(message));
		when(outboxKafkaTemplate.send(anyString(), anyString(), anyString()))
				.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("still down")));

		var result = service.relayPending();

		assertThat(result).isEqualTo(new OutboxRelayService.RelayResult(1, 0, 0, 1));
		assertThat(message.isDead()).isTrue();
		assertThat(message.getAttempts()).isEqualTo(3);
		assertThat(counter("dead")).isEqualTo(1.0);
	}

	@Test
	void emptyBatchDoesNotTouchTheBroker() {
		when(outboxMessageRepository.lockPendingBatch(BATCH_SIZE)).thenReturn(List.of());

		var result = service.relayPending();

		assertThat(result.published()).isZero();
		verifyNoInteractions(outboxKafkaTemplate);
		assertThat(registry.find(PaymentsMetrics.OUTBOX_EVENTS).counters()).isEmpty();
	}

	/**
	 * Остановка приложения не должна «портить» строку: прерывание — не отказ публикации.
	 * Флаг потоку возвращается, батч обрывается, строка остаётся NEW без attempts.
	 */
	@Test
	@SuppressWarnings({"unchecked", "rawtypes"})
	void interruptionStopsTheBatchAndLeavesMessageUntouched() throws Exception {
		var message = message();
		when(outboxMessageRepository.lockPendingBatch(BATCH_SIZE)).thenReturn(List.of(message));
		CompletableFuture stuck = mock(CompletableFuture.class);
		when(stuck.get(anyLong(), any(TimeUnit.class))).thenThrow(new InterruptedException("shutdown"));
		when(outboxKafkaTemplate.send(anyString(), anyString(), anyString())).thenReturn(stuck);

		try {
			var result = service.relayPending();

			assertThat(result).isEqualTo(new OutboxRelayService.RelayResult(1, 0, 0, 0));
			assertThat(message.getStatus()).isEqualTo(OutboxStatus.NEW);
			assertThat(message.getAttempts()).isZero();
			assertThat(Thread.currentThread().isInterrupted()).isTrue();
		} finally {
			// Сбрасываем флаг: иначе он «протечёт» в следующие тесты того же потока.
			Thread.interrupted();
		}
	}

	@Test
	void cleanupDelegatesOnlyPublishedMessagesToRepository() {
		var cutoff = Instant.parse("2026-11-20T00:00:00Z");
		when(outboxMessageRepository.deleteByStatusAndPublishedAtBefore(OutboxStatus.PUBLISHED, cutoff))
				.thenReturn(7);

		assertThat(service.deletePublishedBefore(cutoff)).isEqualTo(7);
	}

	private double counter(String result) {
		return registry.get(PaymentsMetrics.OUTBOX_EVENTS).tag("result", result).counter().count();
	}

	private static OutboxMessage message() {
		var transferId = UUID.randomUUID();
		return OutboxMessage.pending("transfer.initiated", TOPIC, transferId.toString(), transferId,
				"{\"transferId\":\"%s\"}".formatted(transferId));
	}

	private static OutboxProperties properties(int maxAttempts) {
		return new OutboxProperties(
				new OutboxProperties.Relay(true, Duration.ofMillis(100), BATCH_SIZE, Duration.ofSeconds(5),
						maxAttempts, Duration.ofSeconds(5), Duration.ofMinutes(5)),
				new OutboxProperties.Cleanup(true, Duration.ofHours(1), Duration.ofMinutes(5), Duration.ofDays(7)));
	}
}
