package com.fintech.payments.transfer.event;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Событие "перевод инициирован и исполнен". Публикуется после коммита транзакции
 * и уходит в Kafka для асинхронных проверок (антифрод).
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
}
