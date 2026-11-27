package com.fintech.payments.common.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Единый обработчик ошибок. Возвращает ProblemDetail (RFC 7807):
 * стандартные поля status/title/detail/type + собственные свойства (errors, timestamp).
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

	@ExceptionHandler(ResourceNotFoundException.class)
	public ProblemDetail handleNotFound(ResourceNotFoundException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
		problem.setTitle("Resource not found");
		problem.setType(URI.create("https://api.payments.local/errors/not-found"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ProblemDetail handleValidation(MethodArgumentNotValidException ex) {
		Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream()
				.collect(Collectors.toMap(
						error -> error.getField(),
						error -> Objects.requireNonNullElse(error.getDefaultMessage(), "invalid value"),
						(first, duplicate) -> first,
						LinkedHashMap::new));

		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Request validation failed");
		problem.setTitle("Validation failed");
		problem.setType(URI.create("https://api.payments.local/errors/validation"));
		problem.setProperty("errors", errors);
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	public ProblemDetail handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
				"Parameter '%s' has invalid value '%s'".formatted(ex.getName(), ex.getValue()));
		problem.setTitle("Invalid request parameter");
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(BusinessRuleException.class)
	public ProblemDetail handleBusinessRule(BusinessRuleException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
		problem.setTitle("Business rule violation");
		problem.setType(URI.create("https://api.payments.local/errors/business-rule"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(ConflictException.class)
	public ProblemDetail handleConflict(ConflictException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
		problem.setTitle("Conflict");
		problem.setType(URI.create("https://api.payments.local/errors/conflict"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(BadRequestException.class)
	public ProblemDetail handleBadRequest(BadRequestException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
		problem.setTitle("Bad request");
		problem.setType(URI.create("https://api.payments.local/errors/bad-request"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	public ProblemDetail handleMissingHeader(MissingRequestHeaderException ex) {
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
				"Required header '%s' is missing".formatted(ex.getHeaderName()));
		problem.setTitle("Missing request header");
		problem.setType(URI.create("https://api.payments.local/errors/bad-request"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	/**
	 * Конкурентное изменение строки, которое не удалось сериализовать блокировкой.
	 * Клиент может безопасно повторить запрос (для перевода — с тем же Idempotency-Key).
	 */
	@ExceptionHandler(ObjectOptimisticLockingFailureException.class)
	public ProblemDetail handleOptimisticLock(ObjectOptimisticLockingFailureException ex) {
		log.warn("Optimistic lock conflict", ex);
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
				"Resource was modified concurrently, please retry");
		problem.setTitle("Concurrent modification");
		problem.setType(URI.create("https://api.payments.local/errors/conflict"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}

	/**
	 * Страховка на уровне БД: нарушение констрейнта (например, идемпотентность или CHECK).
	 * Исключение логируется, наружу отдаётся 409 без деталей БД.
	 */
	@ExceptionHandler(DataIntegrityViolationException.class)
	public ProblemDetail handleDataIntegrityViolation(DataIntegrityViolationException ex) {
		log.warn("Data integrity violation", ex);
		var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
				"Request conflicts with the current state of the resource");
		problem.setTitle("Data conflict");
		problem.setType(URI.create("https://api.payments.local/errors/conflict"));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}
}
