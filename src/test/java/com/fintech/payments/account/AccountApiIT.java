package com.fintech.payments.account;

import com.fintech.payments.account.domain.AccountStatus;
import com.fintech.payments.account.dto.AccountResponse;
import com.fintech.payments.account.dto.CreateAccountRequest;
import com.fintech.payments.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.stream.Stream;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Граничные сценарии счетов на реальной БД: дефолты, нормализация,
 * ограничения колонок и CHECK-констрейнты — то, что MockMvc-срез с моком
 * сервиса проверить не может.
 *
 * Ни один невалидный запрос не должен оставлять строку в accounts:
 * проверяем не только код ответа, но и отсутствие побочных эффектов.
 */
class AccountApiIT extends AbstractIntegrationTest {

	private static final String ACCOUNTS_URL = "/api/v1/accounts";

	@Test
	void createAppliesDefaultsAndNormalizesCurrency() throws Exception {
		var withDefaults = read(mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"ownerName\":\"Alice\"}"))
				.andExpect(status().isCreated())
				.andReturn(), AccountResponse.class);

		assertThat(withDefaults.currency()).isEqualTo("RUB");
		assertThat(withDefaults.balance()).isEqualByComparingTo("0.00");
		assertThat(withDefaults.status()).isEqualTo(AccountStatus.ACTIVE);

		var normalized = read(mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new CreateAccountRequest("  Bob  ", "usd", new BigDecimal("10.5")))))
				.andExpect(status().isCreated())
				.andReturn(), AccountResponse.class);

		assertThat(normalized.ownerName()).isEqualTo("Bob");
		assertThat(normalized.currency()).isEqualTo("USD");
		assertThat(normalized.balance()).isEqualByComparingTo("10.50");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidAccountRequests")
	void invalidAccountIsRejectedAndWritesNothing(String caseName, String body, String invalidField)
			throws Exception {
		expectValidationError(mockMvc.perform(post(ACCOUNTS_URL)
				.contentType(MediaType.APPLICATION_JSON)
				.content(body)), invalidField);

		assertThat(accountsCount()).isZero();
	}

	@Test
	void malformedJsonIsRejectedAndWritesNothing() throws Exception {
		expectProblem(mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"ownerName\": \"Alice\", \"balance\": ")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body");

		assertThat(accountsCount()).isZero();
	}

	@Test
	void ownerNameLengthBoundaryIsEnforcedByValidationAndDatabase() throws Exception {
		mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new CreateAccountRequest("a".repeat(200), "RUB", BigDecimal.TEN))))
				.andExpect(status().isCreated());

		expectValidationError(mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new CreateAccountRequest("a".repeat(201), "RUB", BigDecimal.TEN)))),
				"ownerName");

		assertThat(accountsCount()).isEqualTo(1);
	}

	@Test
	void invalidUuidIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(get(ACCOUNTS_URL + "/not-a-uuid")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'id' has invalid value 'not-a-uuid'"));
	}

	@Test
	void unknownAccountIsNotFound() throws Exception {
		var id = UUID.randomUUID();

		expectProblem(mockMvc.perform(get(ACCOUNTS_URL + "/{id}", id)),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found")
				.andExpect(jsonPath("$.detail").value("Account %s not found".formatted(id)));
	}

	@Test
	void unsupportedMediaTypeIsProblemDetail() throws Exception {
		expectProblem(mockMvc.perform(post(ACCOUNTS_URL)
						.contentType(MediaType.TEXT_PLAIN)
						.content("{\"ownerName\":\"Alice\"}")),
				HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported-media-type", "Unsupported media type");
	}

	@Test
	void unknownEndpointIsProblemDetail() throws Exception {
		expectProblem(mockMvc.perform(get("/api/v1/does-not-exist")),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found");
	}

	private static Stream<Arguments> invalidAccountRequests() {
		return Stream.of(
				Arguments.of("missing ownerName", "{}", "ownerName"),
				Arguments.of("blank ownerName", body("   ", "RUB", "10.00"), "ownerName"),
				Arguments.of("invalid currency", body("Alice", "RU1", "10.00"), "currency"),
				Arguments.of("negative balance", body("Alice", "RUB", "-0.01"), "initialBalance"),
				Arguments.of("balance with 3 decimals", body("Alice", "RUB", "10.001"), "initialBalance"),
				Arguments.of("balance with 18 integer digits",
						body("Alice", "RUB", "100000000000000000.00"), "initialBalance")
		);
	}

	private static String body(String ownerName, String currency, String balance) {
		return """
				{"ownerName":"%s","currency":"%s","initialBalance":%s}
				""".formatted(ownerName, currency, balance);
	}

	private Integer accountsCount() {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM accounts", Integer.class);
	}

	private String json(Object value) throws Exception {
		return objectMapper.writeValueAsString(value);
	}
}
