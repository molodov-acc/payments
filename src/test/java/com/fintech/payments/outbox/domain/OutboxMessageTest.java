package com.fintech.payments.outbox.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Поведение строки outbox: переходы состояний проверяются без БД и без Spring.
 * Это дешёвые тесты на инварианты, которые легко сломать рефакторингом:
 * «новая строка сразу доступна релею», «attempts только растёт»,
 * «после лимита попыток строка паркуется».
 */
class OutboxMessageTest {

	@Test
	void pendingMessageIsReadyForRelayImmediately() {
		var message = message();

		assertThat(message.getStatus()).isEqualTo(OutboxStatus.NEW);
		assertThat(message.isPending()).isTrue();
		assertThat(message.isDead()).isFalse();
		assertThat(message.getAttempts()).isZero();
		assertThat(message.getPublishedAt()).isNull();
		assertThat(message.getCreatedAt()).isNotNull();
		// Свежая строка не должна ждать backoff: next_attempt_at == created_at.
		assertThat(message.getNextAttemptAt()).isEqualTo(message.getCreatedAt());
	}

	@Test
	void markPublishedFixesStatusAndTimestamp() {
		var message = message();

		message.markPublished();

		assertThat(message.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
		assertThat(message.getPublishedAt()).isNotNull();
		assertThat(message.isPending()).isFalse();
		assertThat(message.isDead()).isFalse();
	}

	@Test
	void failureBelowLimitKeepsMessagePendingAndSchedulesRetry() {
		var message = message();
		var retryAt = Instant.now().plusSeconds(30);

		message.registerFailure("broker down", retryAt, 3);

		assertThat(message.getAttempts()).isEqualTo(1);
		assertThat(message.getLastError()).isEqualTo("broker down");
		assertThat(message.getNextAttemptAt()).isEqualTo(retryAt);
		// Ниже лимита строка остаётся в работе — иначе одна сетевая ошибка
		// требовала бы ручного вмешательства.
		assertThat(message.getStatus()).isEqualTo(OutboxStatus.NEW);
	}

	@Test
	void failureAtLimitParksMessageAsFailed() {
		var message = message();
		var retryAt = Instant.now();

		message.registerFailure("first", retryAt, 2);
		message.registerFailure("second", retryAt, 2);

		assertThat(message.getAttempts()).isEqualTo(2);
		assertThat(message.isDead()).isTrue();
		assertThat(message.isPending()).isFalse();
	}

	@Test
	void longErrorIsTruncatedToColumnWidth() {
		var message = message();

		message.registerFailure("x".repeat(800), Instant.now(), 3);

		// varchar(500): без обрезки UPDATE упал бы на уровне БД и строка
		// осталась бы в NEW навсегда — с «вечным» ретраем одного и того же сбоя.
		assertThat(message.getLastError()).hasSize(500);
	}

	private static OutboxMessage message() {
		return OutboxMessage.pending(
				"transfer.initiated",
				"transfer.initiated",
				UUID.randomUUID().toString(),
				UUID.randomUUID(),
				"{\"transferId\":\"00000000-0000-0000-0000-000000000000\"}");
	}
}
