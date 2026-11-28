package com.fintech.payments.transfer.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Событие "перевод инициирован, деньги ещё не двигались". Публикуется после коммита
 * создания перевода и уходит в Kafka; консьюмер антифрода решает, исполнять ли перевод.
 * Только примитивы/UUID: контракт события не зависит от JPA-сущностей.
 */
public record TransferInitiatedEvent(
		UUID transferId,
		UUID fromAccountId,
		UUID toAccountId,
		BigDecimal amount,
		String currency,
		Instant occurredAt
) {

	/**
	 * Имя события для outbox (колонка event_type). Совпадает с именем топика
	 * по умолчанию, но это разные роли: топик можно переопределить конфигом,
	 * а тип события — часть контракта данных.
	 */
	public static final String EVENT_TYPE = "transfer.initiated";
}

