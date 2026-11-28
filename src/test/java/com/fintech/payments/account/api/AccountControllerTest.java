package com.fintech.payments.account.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.account.domain.AccountStatus;
import com.fintech.payments.account.dto.AccountResponse;
import com.fintech.payments.account.dto.CreateAccountRequest;
import com.fintech.payments.account.service.AccountService;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-контракт счетов без БД: только маршрутизация, Jackson, Bean Validation
 * и GlobalExceptionHandler. Сервис замокан — проверяем, что неверный запрос
 * не доходит до бизнес-логики, а ошибка приходит единым ProblemDetail.
 *
 * Почему @WebMvcTest, а не полный IT: десятки негативных кейсов на одном
 * контексте выполняются за секунды и не требуют Docker; связка с реальной БД
 * проверяется отдельно в AccountApiIT.
 */
@WebMvcTest(AccountController.class)
class AccountControllerTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@MockitoBean
	private AccountService accountService;

	@Test
	void createReturns201WithLocationAndBody() throws Exception {
		var id = UUID.randomUUID();
		var response = new AccountResponse(id, "Alice", "RUB", new BigDecimal("100.00"),
				AccountStatus.ACTIVE, Instant.parse("2026-11-28T10:00:00Z"), Instant.parse("2026-11-28T10:00:00Z"));
		when(accountService.create(any())).thenReturn(response);

		mockMvc.perform(post("/api/v1/accounts")
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new CreateAccountRequest("Alice", "RUB", new BigDecimal("100.00")))))
				.andExpect(status().isCreated())
				.andExpect(header().string("Location", endsWith("/api/v1/accounts/" + id)))
				.andExpect(jsonPath("$.id").value(id.toString()))
				.andExpect(jsonPath("$.currency").value("RUB"))
				.andExpect(jsonPath("$.balance").value(100.00));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidAccountRequests")
	void invalidRequestIsRejectedBeforeService(String caseName, CreateAccountRequest request, String invalidField)
			throws Exception {
		expectValidationError(mockMvc.perform(post("/api/v1/accounts")
				.contentType(MediaType.APPLICATION_JSON)
				.content(json(request))), invalidField);

		verifyNoInteractions(accountService);
	}

	@Test
	void malformedJsonIsBadRequestWithoutParserDetails() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/accounts")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"ownerName\": ")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body")
				.andExpect(jsonPath("$.detail").value("Request body cannot be parsed"));

		verifyNoInteractions(accountService);
	}

	@Test
	void invalidUuidIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(get("/api/v1/accounts/not-a-uuid")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'id' has invalid value 'not-a-uuid'"));

		verifyNoInteractions(accountService);
	}

	@Test
	void unknownAccountIsNotFound() throws Exception {
		var id = UUID.randomUUID();
		when(accountService.getById(id)).thenThrow(new ResourceNotFoundException("Account %s not found".formatted(id)));

		expectProblem(mockMvc.perform(get("/api/v1/accounts/{id}", id)),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found")
				.andExpect(jsonPath("$.detail").value("Account %s not found".formatted(id)));
	}

	@Test
	void unsupportedMediaTypeIsProblemDetail() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/accounts")
						.contentType(MediaType.TEXT_PLAIN)
						.content("{}")),
				HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported-media-type", "Unsupported media type")
				.andExpect(jsonPath("$.detail", containsString("text/plain")));

		verifyNoInteractions(accountService);
	}

	@Test
	void unsupportedMethodIsProblemDetail() throws Exception {
		expectProblem(mockMvc.perform(delete("/api/v1/accounts/{id}", UUID.randomUUID())),
				HttpStatus.METHOD_NOT_ALLOWED, "method-not-allowed", "Method not allowed")
				.andExpect(jsonPath("$.detail", containsString("DELETE")));

		verifyNoInteractions(accountService);
	}

	private static Stream<Arguments> invalidAccountRequests() {
		return Stream.of(
				Arguments.of("blank ownerName",
						new CreateAccountRequest("   ", "RUB", BigDecimal.TEN), "ownerName"),
				Arguments.of("ownerName longer than 200",
						new CreateAccountRequest("a".repeat(201), "RUB", BigDecimal.TEN), "ownerName"),
				Arguments.of("currency with digits",
						new CreateAccountRequest("Alice", "RU1", BigDecimal.TEN), "currency"),
				Arguments.of("negative initialBalance",
						new CreateAccountRequest("Alice", "RUB", new BigDecimal("-0.01")), "initialBalance"),
				Arguments.of("initialBalance with 3 decimals",
						new CreateAccountRequest("Alice", "RUB", new BigDecimal("10.001")), "initialBalance")
		);
	}

	private String json(Object value) throws Exception {
		return objectMapper.writeValueAsString(value);
	}
}
