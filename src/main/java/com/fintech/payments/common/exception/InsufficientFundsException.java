package com.fintech.payments.common.exception;

/**
 * Недостаточно средств на счёте-источнике. HTTP 422 (бизнес-правило, не формат запроса).
 */
public class InsufficientFundsException extends BusinessRuleException {

	public InsufficientFundsException(String message) {
		super(message);
	}
}
