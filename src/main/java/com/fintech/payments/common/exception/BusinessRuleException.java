package com.fintech.payments.common.exception;

/**
 * Нарушение бизнес-правила, которое не является ошибкой формата запроса.
 * HTTP 422 Unprocessable Entity.
 */
public class BusinessRuleException extends RuntimeException {

	public BusinessRuleException(String message) {
		super(message);
	}
}
