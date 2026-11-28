package com.fintech.payments.common.exception;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.MapBindingResult;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

	private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

	@Test
	void notFoundIsMappedTo404() {
		var problem = handler.handleNotFound(new ResourceNotFoundException("Account 42 not found"));

		assertProblem(problem, HttpStatus.NOT_FOUND, "Resource not found", "not-found");
		assertThat(problem.getDetail()).isEqualTo("Account 42 not found");
	}

	@Test
	void businessRuleIsMappedTo422() {
		var problem = handler.handleBusinessRule(new BusinessRuleException("Currency mismatch"));

		assertProblem(problem, HttpStatus.UNPROCESSABLE_ENTITY, "Business rule violation", "business-rule");
		assertThat(problem.getDetail()).isEqualTo("Currency mismatch");
	}

	@Test
	void insufficientFundsIsMappedTo422AsBusinessRule() {
		var problem = handler.handleBusinessRule(new InsufficientFundsException("Insufficient funds on account X"));

		assertProblem(problem, HttpStatus.UNPROCESSABLE_ENTITY, "Business rule violation", "business-rule");
	}

	@Test
	void conflictIsMappedTo409() {
		var problem = handler.handleConflict(new ConflictException("Idempotency-Key was already used"));

		assertProblem(problem, HttpStatus.CONFLICT, "Conflict", "conflict");
	}

	@Test
	void badRequestIsMappedTo400() {
		var problem = handler.handleBadRequest(new BadRequestException("Idempotency-Key is too short"));

		assertProblem(problem, HttpStatus.BAD_REQUEST, "Bad request", "bad-request");
	}

	@Test
	void optimisticLockIsMappedTo409() {
		var problem = handler.handleOptimisticLock(
				new ObjectOptimisticLockingFailureException("Account", UUID.randomUUID()));

		assertProblem(problem, HttpStatus.CONFLICT, "Concurrent modification", "conflict");
	}

	@Test
	void pessimisticLockIsMappedTo409() {
		var problem = handler.handlePessimisticLock(new CannotAcquireLockException("could not obtain lock"));

		assertProblem(problem, HttpStatus.CONFLICT, "Concurrent modification", "conflict");
	}

	@Test
	void dataIntegrityViolationIsMappedTo409WithoutDatabaseDetails() {
		var problem = handler.handleDataIntegrityViolation(
				new DataIntegrityViolationException("duplicate key value violates unique constraint \"uq_x\""));

		assertProblem(problem, HttpStatus.CONFLICT, "Data conflict", "conflict");
		assertThat(problem.getDetail()).doesNotContain("duplicate key");
	}

	@Test
	void unsupportedMethodIsMappedTo405() {
		var problem = handler.handleMethodNotSupported(
				new HttpRequestMethodNotSupportedException("PUT", List.of("GET", "POST")));

		assertProblem(problem, HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "method-not-allowed");
		assertThat(problem.getDetail())
				.contains("PUT")
				.contains("GET")
				.contains("POST");
	}

	@Test
	void unsupportedMediaTypeIsMappedTo415() {
		var problem = handler.handleUnsupportedMediaType(
				new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON)));

		assertProblem(problem, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type", "unsupported-media-type");
		assertThat(problem.getDetail())
				.contains("text/plain")
				.contains("application/json");
	}

	@Test
	void unknownEndpointIsMappedTo404() {
		var problem = handler.handleNoResource(new NoResourceFoundException(HttpMethod.GET, "/api/v1/unknown"));

		assertProblem(problem, HttpStatus.NOT_FOUND, "Resource not found", "not-found");
		assertThat(problem.getDetail())
				.contains("GET")
				.contains("/api/v1/unknown");
	}

	@Test
	void malformedBodyIsMappedTo400WithoutParserDetails() {
		var problem = handler.handleUnreadableBody(new HttpMessageNotReadableException("bad json"));

		assertProblem(problem, HttpStatus.BAD_REQUEST, "Malformed request body", "bad-request");
		assertThat(problem.getDetail()).doesNotContain("bad json");
	}

	@Test
	void validationErrorsAreExposedAsFieldMap() throws Exception {
		var bindingResult = new MapBindingResult(new HashMap<>(), "request");
		bindingResult.rejectValue("amount", "Positive", "must be greater than 0");
		var method = GlobalExceptionHandlerTest.class.getDeclaredMethod("target", String.class);

		var problem = handler.handleValidation(
				new MethodArgumentNotValidException(new MethodParameter(method, 0), bindingResult));

		assertProblem(problem, HttpStatus.BAD_REQUEST, "Validation failed", "validation");
		assertThat(problem.getProperties())
				.containsEntry("errors", Map.of("amount", "must be greater than 0"));
	}

	private static void assertProblem(ProblemDetail problem, HttpStatus status, String title, String type) {
		assertThat(problem.getStatus()).isEqualTo(status.value());
		assertThat(problem.getTitle()).isEqualTo(title);
		assertThat(problem.getType()).isEqualTo(URI.create("https://api.payments.local/errors/" + type));
		assertThat(problem.getProperties()).containsKey("timestamp");
	}

	@SuppressWarnings("unused")
	private static void target(String value) {
	}
}
