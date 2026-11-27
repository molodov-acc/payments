package com.fintech.payments.transfer.dto;

import com.fintech.payments.transfer.domain.TransferStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Представление перевода для REST. statusReason заполняется только для FAILED/REJECTED.
 * createdAt — момент создания; текущий статус мог измениться после ответа,
 * актуальное состояние читается через GET /api/v1/transfers/{id}.
 */
public record TransferResponse(
		UUID id,
		UUID fromAccountId,
		UUID toAccountId,
		BigDecimal amount,
		String currency,
		TransferStatus status,
		String description,
		String statusReason,
		Instant createdAt
) {
}

