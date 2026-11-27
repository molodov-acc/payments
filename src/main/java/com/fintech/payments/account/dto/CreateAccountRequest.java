package com.fintech.payments.account.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record CreateAccountRequest(

		@NotBlank(message = "ownerName must not be blank")
		@Size(max = 200, message = "ownerName must be at most 200 characters")
		String ownerName,

		@Pattern(regexp = "[A-Za-z]{3}", message = "currency must be a 3-letter ISO 4217 code, e.g. RUB")
		String currency,

		@DecimalMin(value = "0.00", message = "initialBalance must be greater than or equal to 0")
		@Digits(integer = 17, fraction = 2, message = "initialBalance must have at most 2 decimal places")
		BigDecimal initialBalance
) {
}
