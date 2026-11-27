package com.fintech.payments.transfer.dto;

import com.fintech.payments.transfer.domain.TransferStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TransferResponse(
		UUID id,
		UUID fromAccountId,
		UUID toAccountId,
		BigDecimal amount,
		String currency,
		TransferStatus status,
		String description,
		Instant createdAt
) {
}
