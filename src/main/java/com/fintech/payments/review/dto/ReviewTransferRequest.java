package com.fintech.payments.review.dto;

import com.fintech.payments.review.domain.ReviewAction;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Решение по переводу в ручном разборе.
 * comment обязателен для REJECT — условная валидация не выражается
 * стандартными аннотациями, поэтому проверка живёт в TransferReviewFacade.
 */
public record ReviewTransferRequest(

		@NotNull(message = "action must not be null")
		ReviewAction action,

		@Size(max = 500, message = "comment must be at most 500 characters")
		String comment
) {
}
