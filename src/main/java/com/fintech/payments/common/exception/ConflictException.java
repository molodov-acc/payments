package com.fintech.payments.common.exception;

/**
 * Конфликт с текущим состоянием ресурса: повторное использование Idempotency-Key
 * с другим телом запроса, конкурентное изменение и т.п. HTTP 409.
 */
public class ConflictException extends RuntimeException {

	public ConflictException(String message) {
		super(message);
	}
}
