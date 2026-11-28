package com.fintech.payments.transfer.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.common.dto.PageResponse;
import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.service.TransferCreationResult;
import com.fintech.payments.transfer.service.TransferFacade;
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
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-контракт переводов: заголовок Idempotency-Key, Bean Validation,
 * конвертация path/query-параметров и маппинг доменных исключений в ProblemDetail.
 * Фасад замокан: транзакции, БД и Kafka здесь не проверяются — это TransferApiNegativeIT.
 */
@WebMvcTest(TransferController.class)
class TransferControllerTest {

	private static final String IDEMPOTENCY_KEY = "idem-key-123";
	private static final Instant CREATED_AT = Instant.parse("2026-11-28T10:00:00Z");

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@MockitoBean
	private TransferFacade transferFacade;

	@Test
	void createReturns201WithLocationAndPendingStatus() throws Exception {
		var from = UUID.randomUUID();
		var to = UUID.randomUUID();
		var response = response(UUID.randomUUID(), from, to, TransferStatus.PENDING);
		when(transferFacade.create(eq(IDEMPOTENCY_KEY), any()))
				.thenReturn(new TransferCreationResult(response, false));

		mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request(from, to, "100.00", "rent"))))
				.andExpect(status().isCreated())
				.andExpect(header().string("Location", endsWith("/api/v1/transfers/" + response.id())))
				.andExpect(jsonPath("$.id").value(response.id().toString()))
				.andExpect(jsonPath("$.status").value("PENDING"))
				.andExpect(jsonPath("$.amount").value(100.00));
	}

	@Test
	void replayReturns200WithSameBody() throws Exception {
		var from = UUID.randomUUID();
		var to = UUID.randomUUID();
		var response = response(UUID.randomUUID(), from, to, TransferStatus.PENDING);
		when(transferFacade.create(eq(IDEMPOTENCY_KEY), any()))
				.thenReturn(new TransferCreationResult(response, true));

		mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request(from, to, "100.00", null))))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.id").value(response.id().toString()));
	}

	@Test
	void missingIdempotencyKeyIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers")
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request(UUID.randomUUID(), UUID.randomUUID(), "100.00", null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Missing request header")
				.andExpect(jsonPath("$.detail").value("Required header 'Idempotency-Key' is missing"));

		verifyNoInteractions(transferFacade);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("invalidTransferRequests")
	void invalidBodyIsRejectedBeforeFacade(String caseName, CreateTransferRequest request, String invalidField)
			throws Exception {
		expectValidationError(mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request))), invalidField);

		verifyNoInteractions(transferFacade);
	}

	@Test
	void malformedJsonIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"amount\": ")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body");

		verifyNoInteractions(transferFacade);
	}

	@Test
	void getByInvalidUuidIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(get("/api/v1/transfers/not-a-uuid")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'id' has invalid value 'not-a-uuid'"));

		verifyNoInteractions(transferFacade);
	}

	@Test
	void unknownTransferIsNotFound() throws Exception {
		var id = UUID.randomUUID();
		when(transferFacade.getById(id))
				.thenThrow(new ResourceNotFoundException("Transfer %s not found".formatted(id)));

		expectProblem(mockMvc.perform(get("/api/v1/transfers/{id}", id)),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found");
	}

	@Test
	void businessRuleViolationIs422() throws Exception {
		when(transferFacade.create(eq(IDEMPOTENCY_KEY), any()))
				.thenThrow(new BusinessRuleException("Source and destination accounts must differ"));

		expectProblem(mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request(UUID.randomUUID(), UUID.randomUUID(), "100.00", null)))),
				HttpStatus.UNPROCESSABLE_ENTITY, "business-rule", "Business rule violation");
	}

	@Test
	void idempotencyConflictIs409() throws Exception {
		when(transferFacade.create(eq(IDEMPOTENCY_KEY), any()))
				.thenThrow(new ConflictException("Idempotency-Key was already used with a different request"));

		expectProblem(mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", IDEMPOTENCY_KEY)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(request(UUID.randomUUID(), UUID.randomUUID(), "100.00", null)))),
				HttpStatus.CONFLICT, "conflict", "Conflict");
	}

	@Test
	void listReturnsStablePageResponse() throws Exception {
		var response = response(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), TransferStatus.FRAUD_CHECK);
		when(transferFacade.list(isNull(), eq(0), eq(20)))
				.thenReturn(new PageResponse<>(List.of(response), 0, 20, 1, 1));

		mockMvc.perform(get("/api/v1/transfers"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.content[0].id").value(response.id().toString()))
				.andExpect(jsonPath("$.page").value(0))
				.andExpect(jsonPath("$.size").value(20))
				.andExpect(jsonPath("$.totalElements").value(1))
				.andExpect(jsonPath("$.totalPages").value(1));
	}

	@Test
	void invalidStatusFilterIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(get("/api/v1/transfers").param("status", "NOPE")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'status' has invalid value 'NOPE'"));

		verifyNoInteractions(transferFacade);
	}

	@Test
	void nonNumericPageIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(get("/api/v1/transfers").param("page", "abc")),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'page' has invalid value 'abc'"));

		verifyNoInteractions(transferFacade);
	}

	private static Stream<Arguments> invalidTransferRequests() {
		var from = UUID.randomUUID();
		var to = UUID.randomUUID();
		return Stream.of(
				Arguments.of("null fromAccountId",
						new CreateTransferRequest(null, to, BigDecimal.TEN, null), "fromAccountId"),
				Arguments.of("null toAccountId",
						new CreateTransferRequest(from, null, BigDecimal.TEN, null), "toAccountId"),
				Arguments.of("null amount",
						new CreateTransferRequest(from, to, null, null), "amount"),
				Arguments.of("zero amount",
						new CreateTransferRequest(from, to, new BigDecimal("0.00"), null), "amount"),
				Arguments.of("negative amount",
						new CreateTransferRequest(from, to, new BigDecimal("-1.00"), null), "amount"),
				Arguments.of("amount with 3 decimals",
						new CreateTransferRequest(from, to, new BigDecimal("10.001"), null), "amount"),
				Arguments.of("amount with 18 integer digits",
						new CreateTransferRequest(from, to, new BigDecimal("100000000000000000.00"), null), "amount"),
				Arguments.of("description longer than 255",
						new CreateTransferRequest(from, to, BigDecimal.TEN, "a".repeat(256)), "description")
		);
	}

	private static CreateTransferRequest request(UUID from, UUID to, String amount, String description) {
		return new CreateTransferRequest(from, to, new BigDecimal(amount), description);
	}

	private static TransferResponse response(UUID id, UUID from, UUID to, TransferStatus status) {
		return new TransferResponse(id, from, to, new BigDecimal("100.00"), "RUB", status, "rent", null, CREATED_AT);
	}

	private String json(Object value) throws Exception {
		return objectMapper.writeValueAsString(value);
	}
}
