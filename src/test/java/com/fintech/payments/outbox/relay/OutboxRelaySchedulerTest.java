package com.fintech.payments.outbox.relay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Планировщик — тонкая обёртка над сервисом, и проверять в ней стоит ровно две вещи:
 * тик не «умирает» от исключения (иначе расписание тихо остановится) и cleanup
 * уважает kill switch.
 */
@ExtendWith(MockitoExtension.class)
class OutboxRelaySchedulerTest {

	@Mock
	private OutboxRelayService outboxRelayService;

	@Test
	void relayTickSwallowsRepositoryFailure() {
		var scheduler = new OutboxRelayScheduler(outboxRelayService, properties(true));
		when(outboxRelayService.relayPending()).thenThrow(new IllegalStateException("db down"));

		assertThatCode(scheduler::relayPending).doesNotThrowAnyException();
	}

	@Test
	void cleanupIsSkippedWhenDisabled() {
		var scheduler = new OutboxRelayScheduler(outboxRelayService, properties(false));

		scheduler.cleanup();

		verifyNoInteractions(outboxRelayService);
	}

	@Test
	void cleanupUsesRetentionAsCutoff() {
		var scheduler = new OutboxRelayScheduler(outboxRelayService, properties(true));
		when(outboxRelayService.deletePublishedBefore(any())).thenReturn(3);

		scheduler.cleanup();

		var captor = ArgumentCaptor.forClass(Instant.class);
		verify(outboxRelayService).deletePublishedBefore(captor.capture());
		assertThat(captor.getValue())
				.isBeforeOrEqualTo(Instant.now().minus(Duration.ofDays(7)));
	}

	private static OutboxProperties properties(boolean cleanupEnabled) {
		return new OutboxProperties(
				new OutboxProperties.Relay(true, Duration.ofSeconds(1), 50, Duration.ofSeconds(5), 10,
						Duration.ofSeconds(5), Duration.ofMinutes(5)),
				new OutboxProperties.Cleanup(cleanupEnabled, Duration.ofHours(1), Duration.ofMinutes(5),
						Duration.ofDays(7)));
	}
}
