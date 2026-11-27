package com.fintech.payments.transfer.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

public record CreateTransferRequest(

		@NotNull(message = "fromAccountId must not be null")
		UUID fromAccountId,

		@NotNull(message = "toAccountId must not be null")
		UUID toAccountId,

		@NotNull(message = "amount must not be null")
		@DecimalMin(value = "0.01", message = "amount must be greater than 0")
		@Digits(integer = 17, fraction = 2, message = "amount must have at most 2 decimal places")
		BigDecimal amount,

		@Size(max = 255, message = "description must be at most 255 characters")
		String description
) {
}
