package com.fintech.payments.common.exception;

/**
 * Невалидный запрос на уровне бизнес-контракта (например, слишком короткий Idempotency-Key).
 * HTTP 400.
 */
public class BadRequestException extends RuntimeException {

	public BadRequestException(String message) {
		super(message);
	}
}
