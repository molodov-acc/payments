package com.fintech.payments.outbox.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Строка Transactional Outbox: «намерение отправить событие», записанное в БД.
 *
 * Ключевое свойство: запись создаётся в транзакции домена (см. OutboxWriter).
 * Если транзакция откатилась, строки нет; если закоммитилась — строка обязательно
 * будет опубликована relay'ем, даже если процесс упадёт сразу после коммита.
 *
 * @Setter здесь намеренно отсутствует: состояние меняется только через поведение
 * (markPublished / registerFailure), чтобы нельзя было «просто переписать статус»
 * и разойтись с инвариантами (published_at <-> PUBLISHED, attempts только вверх).
 */
@Entity
@Table(name = "outbox_messages")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OutboxMessage {

	/**
	 * varchar(500) в DDL. Обрезаем в домене, чтобы длинная ошибка брокера не роняла
	 * UPDATE на уровне БД (тот же приём, что в Transfer.statusReason).
	 */
	private static final int MAX_ERROR_LENGTH = 500;

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "event_type", nullable = false, length = 100)
	private String eventType;

	@Column(name = "topic", nullable = false, length = 200)
	private String topic;

	/**
	 * Kafka-ключ. Для событий перевода — transferId: события одного перевода
	 * попадают в одну партицию и обрабатываются по порядку.
	 */
	@Column(name = "message_key", nullable = false, length = 100)
	private String messageKey;

	/**
	 * id агрегата (для события перевода — transfer.id). По нему оператор ищет
	 * события конкретного перевода при разборе инцидента.
	 */
	@Column(name = "aggregate_id", nullable = false)
	private UUID aggregateId;

	/**
	 * Уже сериализованный JSON. Хранится текстом, а не объектом: relay не должен
	 * знать доменные классы, иначе новый тип события требовал бы правок в relay.
	 */
	@Column(name = "payload", nullable = false, columnDefinition = "text")
	private String payload;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private OutboxStatus status;

	@Column(name = "attempts", nullable = false)
	private int attempts;

	@Column(name = "last_error", length = MAX_ERROR_LENGTH)
	private String lastError;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	/**
	 * Момент, раньше которого строку нельзя брать в работу (backoff после сбоя).
	 * Для новой строки равен createdAt — то есть доступна сразу.
	 */
	@Column(name = "next_attempt_at", nullable = false)
	private Instant nextAttemptAt;

	@Column(name = "published_at")
	private Instant publishedAt;

	/**
	 * Новая строка к публикации. Время ставится в Java, а не в @PrePersist:
	 * до сохранения объект уже валиден, и юнит-тесты не зависят от lifecycle-колбэков.
	 */
	public static OutboxMessage pending(String eventType, String topic, String messageKey,
			UUID aggregateId, String payload) {
		var now = Instant.now();
		var message = new OutboxMessage();
		message.eventType = eventType;
		message.topic = topic;
		message.messageKey = messageKey;
		message.aggregateId = aggregateId;
		message.payload = payload;
		message.status = OutboxStatus.NEW;
		message.attempts = 0;
		message.createdAt = now;
		message.nextAttemptAt = now;
		return message;
	}

	/**
	 * Брокер подтвердил запись. lastError очищается: строка больше не в работе,
	 * но диагностика прошлых сбоев в ней уже не нужна.
	 */
	public void markPublished() {
		this.status = OutboxStatus.PUBLISHED;
		this.publishedAt = Instant.now();
		this.lastError = null;
	}

	/**
	 * Неудачная попытка публикации.
	 *
	 * attempts растёт всегда (это история), а статус меняется только при исчерпании
	 * лимита: до него строка остаётся NEW и будет взята снова после nextAttemptAt.
	 */
	public void registerFailure(String error, Instant retryAt, int maxAttempts) {
		this.attempts++;
		this.lastError = truncate(error);
		this.nextAttemptAt = retryAt;
		if (this.attempts >= maxAttempts) {
			this.status = OutboxStatus.FAILED;
		}
	}

	public boolean isPending() {
		return status == OutboxStatus.NEW;
	}

	public boolean isDead() {
		return status == OutboxStatus.FAILED;
	}

	private static String truncate(String error) {
		if (error == null || error.length() <= MAX_ERROR_LENGTH) {
			return error;
		}
		return error.substring(0, MAX_ERROR_LENGTH);
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof OutboxMessage message)) {
			return false;
		}
		return id != null && id.equals(message.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
