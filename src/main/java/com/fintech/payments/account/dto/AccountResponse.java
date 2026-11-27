package com.fintech.payments.account.dto;

import com.fintech.payments.account.domain.AccountStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record AccountResponse(
		UUID id,
		String ownerName,
		String currency,
		BigDecimal balance,
		AccountStatus status,
		Instant createdAt,
		Instant updatedAt
) {
}
