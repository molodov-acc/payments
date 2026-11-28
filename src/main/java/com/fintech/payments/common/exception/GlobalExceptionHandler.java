package com.fintech.payments.common.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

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
		return problem(HttpStatus.NOT_FOUND, "Resource not found", ex.getMessage(), "not-found");
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ProblemDetail handleValidation(MethodArgumentNotValidException ex) {
		Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream()
				.collect(Collectors.toMap(
						error -> error.getField(),
						error -> Objects.requireNonNullElse(error.getDefaultMessage(), "invalid value"),
						(first, duplicate) -> first,
						LinkedHashMap::new));

		var problem = problem(HttpStatus.BAD_REQUEST, "Validation failed",
				"Request validation failed", "validation");
		problem.setProperty("errors", errors);
		return problem;
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	public ProblemDetail handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
		return problem(HttpStatus.BAD_REQUEST, "Invalid request parameter",
				"Parameter '%s' has invalid value '%s'".formatted(ex.getName(), ex.getValue()),
				"bad-request");
	}

	@ExceptionHandler(BusinessRuleException.class)
	public ProblemDetail handleBusinessRule(BusinessRuleException ex) {
		return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Business rule violation", ex.getMessage(), "business-rule");
	}

	@ExceptionHandler(ConflictException.class)
	public ProblemDetail handleConflict(ConflictException ex) {
		return problem(HttpStatus.CONFLICT, "Conflict", ex.getMessage(), "conflict");
	}

	@ExceptionHandler(BadRequestException.class)
	public ProblemDetail handleBadRequest(BadRequestException ex) {
		return problem(HttpStatus.BAD_REQUEST, "Bad request", ex.getMessage(), "bad-request");
	}

	/**
	 * Неверный или отсутствующий админ-токен (replay DLT). Детали проверки
	 * наружу не отдаём: клиент не должен понимать, «почти угадал» он или нет.
	 */
	@ExceptionHandler(ForbiddenException.class)
	public ProblemDetail handleForbidden(ForbiddenException ex) {
		return problem(HttpStatus.FORBIDDEN, "Forbidden", ex.getMessage(), "forbidden");
	}

	/**
	 * Админская функция выключена конфигурацией: 503, а не 404 — эндпоинт есть,
	 * но временно не работает, и оператору нужна именно эта причина.
	 */
	@ExceptionHandler(ReplayDisabledException.class)
	public ProblemDetail handleReplayDisabled(ReplayDisabledException ex) {
		return problem(HttpStatus.SERVICE_UNAVAILABLE, "Replay disabled", ex.getMessage(), "replay-disabled");
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	public ProblemDetail handleMissingHeader(MissingRequestHeaderException ex) {
		return problem(HttpStatus.BAD_REQUEST, "Missing request header",
				"Required header '%s' is missing".formatted(ex.getHeaderName()), "bad-request");
	}

	/**
	 * Конкурентное изменение строки, которое не удалось сериализовать блокировкой.
	 * Клиент может безопасно повторить запрос (для перевода — с тем же Idempotency-Key).
	 */
	@ExceptionHandler(ObjectOptimisticLockingFailureException.class)
	public ProblemDetail handleOptimisticLock(ObjectOptimisticLockingFailureException ex) {
		log.warn("Optimistic lock conflict", ex);
		return problem(HttpStatus.CONFLICT, "Concurrent modification",
				"Resource was modified concurrently, please retry", "conflict");
	}

	/**
	 * Не удалось взять пессимистичную блокировку: deadlock или lock timeout.
	 * Транзакция откатилась, повтор безопасен (для перевода — с тем же Idempotency-Key).
	 */
	@ExceptionHandler(PessimisticLockingFailureException.class)
	public ProblemDetail handlePessimisticLock(PessimisticLockingFailureException ex) {
		log.warn("Pessimistic lock conflict", ex);
		return problem(HttpStatus.CONFLICT, "Concurrent modification",
				"Resource is locked by another transaction, please retry", "conflict");
	}

	/**
	 * Битый JSON или неподдерживаемый формат тела запроса.
	 * Детали парсера наружу не отдаём: они могут содержать имена полей и классов.
	 */
	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ProblemDetail handleUnreadableBody(HttpMessageNotReadableException ex) {
		log.debug("Malformed request body", ex);
		return problem(HttpStatus.BAD_REQUEST, "Malformed request body",
				"Request body cannot be parsed", "bad-request");
	}

	/**
	 * Неподдерживаемый HTTP-метод (например, PUT на коллекцию).
	 * Без этого обработчика Spring отдаёт 405 без ProblemDetail-тела, и клиент
	 * получает ошибку в другом формате, чем остальной API.
	 */
	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	public ProblemDetail handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
		var supported = ex.getSupportedHttpMethods();
		var detail = supported == null || supported.isEmpty()
				? "HTTP method '%s' is not supported for this endpoint".formatted(ex.getMethod())
				: "HTTP method '%s' is not supported for this endpoint. Supported: %s"
						.formatted(ex.getMethod(), supported);
		return problem(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", detail, "method-not-allowed");
	}

	/**
	 * Неподдерживаемый Content-Type. 415 должен приходить в том же формате,
	 * что и остальные ошибки: клиент не должен разбирать HTML или пустое тело.
	 */
	@ExceptionHandler(HttpMediaTypeNotSupportedException.class)
	public ProblemDetail handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex) {
		var supported = ex.getSupportedMediaTypes();
		var detail = supported == null || supported.isEmpty()
				? "Content type '%s' is not supported".formatted(ex.getContentType())
				: "Content type '%s' is not supported. Supported: %s"
						.formatted(ex.getContentType(), supported);
		return problem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type", detail, "unsupported-media-type");
	}

	/**
	 * Неизвестный URL. Spring Boot 3.2+ бросает NoResourceFoundException вместо
	 * тихого 404 в обход DispatcherServlet: без обработчика тело ответа пустое.
	 */
	@ExceptionHandler(NoResourceFoundException.class)
	public ProblemDetail handleNoResource(NoResourceFoundException ex) {
		return problem(HttpStatus.NOT_FOUND, "Resource not found",
				"No endpoint for %s %s".formatted(ex.getHttpMethod(), ex.getResourcePath()), "not-found");
	}

	/**
	 * Страховка на уровне БД: нарушение констрейнта (например, идемпотентность или CHECK).
	 * Исключение логируется, наружу отдаётся 409 без деталей БД.
	 */
	@ExceptionHandler(DataIntegrityViolationException.class)
	public ProblemDetail handleDataIntegrityViolation(DataIntegrityViolationException ex) {
		log.warn("Data integrity violation", ex);
		return problem(HttpStatus.CONFLICT, "Data conflict",
				"Request conflicts with the current state of the resource", "conflict");
	}

	/**
	 * Единая точка сборки ProblemDetail: status/title/detail/type + timestamp.
	 * type — стабильный URI, по которому клиент может различать ошибки программно.
	 */
	private static ProblemDetail problem(HttpStatus status, String title, String detail, String type) {
		var problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setTitle(title);
		problem.setType(URI.create("https://api.payments.local/errors/" + type));
		problem.setProperty("timestamp", Instant.now());
		return problem;
	}
}
