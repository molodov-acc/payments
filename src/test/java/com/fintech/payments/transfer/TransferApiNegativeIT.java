package com.fintech.payments.transfer;

import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Негативные и граничные сценарии перевода на реальной инфраструктуре.
 *
 * Здесь проверяется то, чего не видит @WebMvcTest: валидация ключа живёт в сервисе,
 * бизнес-правила требуют настоящих счетов, CHECK/FK-констрейнты — живой БД,
 * а недостаток средств проявляется асинхронно после решения антифрода.
 *
 * Инвариант каждого отказа: либо запрос отклонён без побочных эффектов
 * (нет transfers и idempotency_keys), либо перевод дошёл до финального статуса
 * с неизменными балансами.
 */
class TransferApiNegativeIT extends AbstractIntegrationTest {

	private static final String TRANSFERS_URL = "/api/v1/transfers";

	@Test
	void missingIdempotencyKeyIsBadRequestAndWritesNothing() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");

		expectProblem(mockMvc.perform(post(TRANSFERS_URL)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(transfer(from, to, "100.00", null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Missing request header")
				.andExpect(jsonPath("$.detail").value("Required header 'Idempotency-Key' is missing"));

		assertThat(transferCount()).isZero();
		assertThat(idempotencyKeyCount()).isZero();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidIdempotencyKeys")
	void invalidIdempotencyKeyIsBadRequest(String caseName, String key) throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");

		expectProblem(mockMvc.perform(post(TRANSFERS_URL)
						.header("Idempotency-Key", key)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(transfer(from, to, "100.00", null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Bad request")
				.andExpect(jsonPath("$.detail")
						.value("Idempotency-Key must be between 8 and 64 characters long"));

		assertThat(transferCount()).isZero();
		assertThat(idempotencyKeyCount()).isZero();
	}

	@Test
	void sameAccountsAreRejectedAndLeaveNoIdempotencyRecord() throws Exception {
		var account = createAccount("Alice", "1000.00");

		expectProblem(performCreateTransfer(account, account, "100.00", newIdempotencyKey()),
				HttpStatus.UNPROCESSABLE_ENTITY, "business-rule", "Business rule violation")
				.andExpect(jsonPath("$.detail").value("Source and destination accounts must differ"));

		assertThat(transferCount()).isZero();
		assertThat(idempotencyKeyCount()).isZero();
	}

	@Test
	void unknownSourceOrTargetAccountIsNotFound() throws Exception {
		var account = createAccount("Alice", "1000.00");
		var unknown = UUID.randomUUID();

		expectProblem(performCreateTransfer(unknown, account, "100.00", newIdempotencyKey()),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found")
				.andExpect(jsonPath("$.detail").value("Account %s not found".formatted(unknown)));

		expectProblem(performCreateTransfer(account, unknown, "100.00", newIdempotencyKey()),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found")
				.andExpect(jsonPath("$.detail").value("Account %s not found".formatted(unknown)));

		assertThat(transferCount()).isZero();
	}

	@Test
	void currencyMismatchIsUnprocessable() throws Exception {
		var rub = createAccount("Alice", "1000.00");
		var usd = createAccount("Bob", "0.00", "USD");

		expectProblem(performCreateTransfer(rub, usd, "100.00", newIdempotencyKey()),
				HttpStatus.UNPROCESSABLE_ENTITY, "business-rule", "Business rule violation")
				.andExpect(jsonPath("$.detail").value("Currency mismatch: RUB and USD"));

		assertThat(transferCount()).isZero();
	}

	@Test
	void blockedSourceAccountIsUnprocessable() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		jdbcTemplate.update("UPDATE accounts SET status = 'BLOCKED' WHERE id = ?", from);

		expectProblem(performCreateTransfer(from, to, "100.00", newIdempotencyKey()),
				HttpStatus.UNPROCESSABLE_ENTITY, "business-rule", "Business rule violation")
				.andExpect(jsonPath("$.detail").value("Source account %s is not active".formatted(from)));

		assertThat(transferCount()).isZero();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidAmounts")
	void invalidAmountIsRejectedByBeanValidation(String caseName, String amount) throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");

		expectValidationError(performCreateTransfer(from, to, amount, newIdempotencyKey()), "amount");

		assertThat(transferCount()).isZero();
		assertThat(idempotencyKeyCount()).isZero();
	}

	@Test
	void tooLongDescriptionIsRejected() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");

		expectValidationError(mockMvc.perform(post(TRANSFERS_URL)
						.header("Idempotency-Key", newIdempotencyKey())
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new CreateTransferRequest(from, to, BigDecimal.TEN, "a".repeat(256))))),
				"description");

		assertThat(transferCount()).isZero();
	}

	@Test
	void malformedJsonIsRejectedAndWritesNothing() throws Exception {
		expectProblem(mockMvc.perform(post(TRANSFERS_URL)
						.header("Idempotency-Key", newIdempotencyKey())
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"fromAccountId\": ")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body");

		assertThat(transferCount()).isZero();
		assertThat(idempotencyKeyCount()).isZero();
	}

	@Test
	void unknownTransferIsNotFoundAndInvalidUuidIsBadRequest() throws Exception {
		var unknown = UUID.randomUUID();
		expectProblem(mockMvc.perform(get(TRANSFERS_URL + "/{id}", unknown)),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found")
				.andExpect(jsonPath("$.detail").value("Transfer %s not found".formatted(unknown)));

		expectProblem(mockMvc.perform(get(TRANSFERS_URL + "/not-a-uuid")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'id' has invalid value 'not-a-uuid'"));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidPaginationRequests")
	void invalidPaginationOrStatusIsBadRequest(String caseName, String query, String title, String detail)
			throws Exception {
		expectProblem(mockMvc.perform(get(TRANSFERS_URL + query)),
				HttpStatus.BAD_REQUEST, "bad-request", title)
				.andExpect(jsonPath("$.detail").value(detail));
	}

	@Test
	void pageBeyondLastReturnsEmptyPage() throws Exception {
		mockMvc.perform(get(TRANSFERS_URL)
						.param("page", "5")
						.param("size", "20"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.content").isEmpty())
				.andExpect(jsonPath("$.page").value(5))
				.andExpect(jsonPath("$.totalElements").value(0))
				.andExpect(jsonPath("$.totalPages").value(0));
	}

	@Test
	void statusFilterReturnsOnlyQueueItemsInFifoOrder() throws Exception {
		var from = createAccount("Alice", "3000000.00");
		var to = createAccount("Bob", "0.00");

		var firstReview = createTransfer(from, to, "150000.00", newIdempotencyKey());
		awaitTransferStatus(firstReview, TransferStatus.FRAUD_CHECK);

		var completed = createTransfer(from, to, "50000.00", newIdempotencyKey());
		awaitTransferStatus(completed, TransferStatus.COMPLETED);

		var secondReview = createTransfer(from, to, "150000.00", newIdempotencyKey());
		awaitTransferStatus(secondReview, TransferStatus.FRAUD_CHECK);

		mockMvc.perform(get(TRANSFERS_URL)
						.param("status", "FRAUD_CHECK")
						.param("size", "20"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.content.length()").value(2))
				.andExpect(jsonPath("$.content[0].id").value(firstReview.toString()))
				.andExpect(jsonPath("$.content[1].id").value(secondReview.toString()))
				.andExpect(jsonPath("$.totalElements").value(2))
				.andExpect(jsonPath("$.totalPages").value(1));
	}

	/**
	 * Канонический payload для хеша: сумма приводится к scale 2, description
	 * обрезается по краям. 100.0 и 100.00 с "  rent  " и "rent" — один запрос,
	 * поэтому повтор возвращает 200 и тот же перевод, а не 409.
	 */
	@Test
	void replayIgnoresAmountScaleAndDescriptionWhitespace() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var key = newIdempotencyKey();

		var first = read(performCreateTransfer(from, to, "100.0", "  rent  ", key)
				.andExpect(status().isCreated())
				.andReturn(), TransferResponse.class);
		var replay = read(performCreateTransfer(from, to, "100.00", "rent", key)
				.andExpect(status().isOk())
				.andReturn(), TransferResponse.class);

		assertThat(replay.id()).isEqualTo(first.id());
		assertThat(replay.amount()).isEqualByComparingTo("100.00");

		awaitTransferStatus(first.id(), TransferStatus.COMPLETED);
		assertThat(transferCount()).isEqualTo(1);
		assertThat(idempotencyKeyCount()).isEqualTo(1);
		assertThat(readBalance(from)).isEqualByComparingTo("900.00");
		assertThat(readBalance(to)).isEqualByComparingTo("100.00");
	}

	@Test
	void insufficientFundsMarksTransferFailedWithoutMovingMoney() throws Exception {
		var from = createAccount("Alice", "100.00");
		var to = createAccount("Bob", "0.00");

		var transferId = createTransfer(from, to, "500.00", newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.FAILED);
		assertThat(statusReason(transferId)).contains("Insufficient funds");
		assertThat(readBalance(from)).isEqualByComparingTo("100.00");
		assertThat(readBalance(to)).isEqualByComparingTo("0.00");
		assertThat(fraudDecision(transferId)).isEqualTo("APPROVE");
	}

	@Test
	void minimumAmountIsAcceptedAndCompleted() throws Exception {
		var from = createAccount("Alice", "100.00");
		var to = createAccount("Bob", "0.00");

		var transferId = createTransfer(from, to, "0.01", newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(readBalance(from)).isEqualByComparingTo("99.99");
		assertThat(readBalance(to)).isEqualByComparingTo("0.01");
	}

	/**
	 * Гонка на одном Idempotency-Key: ровно один запрос создаёт перевод (201),
	 * остальные либо видят уже сохранённый ключ (200), либо ловят unique violation
	 * и повторяют чтение (TransferFacade). Деньги двигаются один раз.
	 *
	 * Это проверка уровня HTTP -> транзакции -> уникальный индекс, а не мок:
	 * без реального Postgres и блокировок такой сценарий не воспроизвести.
	 */
	@Test
	void concurrentRequestsWithSameKeyCreateSingleTransfer() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var key = newIdempotencyKey();
		var body = json(transfer(from, to, "100.00", "race"));

		int attempts = 5;
		var ready = new CountDownLatch(attempts);
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(attempts);
		List<Integer> statuses = new ArrayList<>();
		try {
			var futures = IntStream.range(0, attempts)
					.mapToObj(i -> executor.submit(() -> {
						ready.countDown();
						start.await(ASYNC_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
						return mockMvc.perform(post(TRANSFERS_URL)
										.header("Idempotency-Key", key)
										.contentType(MediaType.APPLICATION_JSON)
										.content(body))
								.andReturn().getResponse().getStatus();
					}))
					.toList();

			assertThat(ready.await(ASYNC_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
			start.countDown();
			for (var future : futures) {
				statuses.add(future.get(ASYNC_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
			}
		} finally {
			executor.shutdownNow();
		}

		assertThat(statuses).allMatch(status -> status == 200 || status == 201);
		assertThat(statuses.stream().filter(status -> status == 201).count()).isEqualTo(1);

		var transferId = jdbcTemplate.queryForObject("SELECT id FROM transfers", UUID.class);
		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(transferCount()).isEqualTo(1);
		assertThat(idempotencyKeyCount()).isEqualTo(1);
		assertThat(readBalance(from)).isEqualByComparingTo("900.00");
		assertThat(readBalance(to)).isEqualByComparingTo("100.00");
	}

	private ResultActions performCreateTransfer(UUID from, UUID to, String amount, String description, String key)
			throws Exception {
		return mockMvc.perform(post(TRANSFERS_URL)
				.header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON)
				.content(json(transfer(from, to, amount, description))));
	}

	private static CreateTransferRequest transfer(UUID from, UUID to, String amount, String description) {
		return new CreateTransferRequest(from, to, new BigDecimal(amount), description);
	}

	private static Stream<Arguments> invalidIdempotencyKeys() {
		return Stream.of(
				Arguments.of("too short", "short"),
				Arguments.of("too long", "a".repeat(65)),
				Arguments.of("blank", "        ")
		);
	}

	private static Stream<Arguments> invalidAmounts() {
		return Stream.of(
				Arguments.of("zero", "0.00"),
				Arguments.of("negative", "-1.00"),
				Arguments.of("3 decimals", "10.001"),
				Arguments.of("18 integer digits", "100000000000000000.00")
		);
	}

	private static Stream<Arguments> invalidPaginationRequests() {
		return Stream.of(
				Arguments.of("negative page", "?page=-1", "Bad request",
						"page must be greater than or equal to 0"),
				Arguments.of("zero size", "?size=0", "Bad request",
						"size must be between 1 and 100"),
				Arguments.of("too large size", "?size=101", "Bad request",
						"size must be between 1 and 100"),
				Arguments.of("non-numeric page", "?page=abc", "Invalid request parameter",
						"Parameter 'page' has invalid value 'abc'"),
				Arguments.of("unknown status", "?status=NOPE", "Invalid request parameter",
						"Parameter 'status' has invalid value 'NOPE'")
		);
	}

	private int transferCount() {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM transfers", Integer.class);
	}

	private int idempotencyKeyCount() {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys", Integer.class);
	}

	private String statusReason(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT status_reason FROM transfers WHERE id = ?", String.class, transferId);
	}

	private String fraudDecision(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT decision FROM fraud_checks WHERE transfer_id = ?", String.class, transferId);
	}

	private String json(Object value) throws Exception {
		return objectMapper.writeValueAsString(value);
	}
}
