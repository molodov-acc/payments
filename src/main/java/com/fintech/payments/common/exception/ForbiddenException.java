package com.fintech.payments.common.exception;

/**
 * Доступ запрещён (401/403 в терминах HTTP). Пока в проекте нет Spring Security,
 * используется только админскими эндпоинтами с общим секретом.
 *
 * Отдельный тип, а не AccessDeniedException из Spring Security: тот обрабатывается
 * только при подключённом security-фильтре и без него до @RestControllerAdvice
 * доходит как обычная 500.
 */
public class ForbiddenException extends RuntimeException {

	public ForbiddenException(String message) {
		super(message);
	}
}
