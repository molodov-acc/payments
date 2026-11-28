package com.fintech.payments.review.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.review.domain.ReviewAction;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.review.service.TransferReviewFacade;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-контракт ручного разбора: обязательный X-Reviewer-Id, валидация решения,
 * конвертация enum и маппинг конфликтов. Фасад замокан; реальные транзакции
 * и аудит проверяются в TransferReviewFlowIT.
 */
@WebMvcTest(TransferReviewController.class)
class TransferReviewControllerTest {

	private static final String REVIEWER = "reviewer-7";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private ObjectMapper objectMapper;

	@MockitoBean
	private TransferReviewFacade transferReviewFacade;

	@Test
	void approveReturnsFreshTransferState() throws Exception {
		var id = UUID.randomUUID();
		var response = new TransferResponse(id, UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("150000.00"), "RUB", TransferStatus.COMPLETED, "rent", null,
				Instant.parse("2026-11-28T10:00:00Z"));
		when(transferReviewFacade.review(eq(id), eq(REVIEWER), any())).thenReturn(response);

		mockMvc.perform(post("/api/v1/transfers/{id}/review", id)
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null))))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.id").value(id.toString()))
				.andExpect(jsonPath("$.status").value("COMPLETED"));
	}

	@Test
	void missingReviewerHeaderIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", UUID.randomUUID())
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Missing request header")
				.andExpect(jsonPath("$.detail").value("Required header 'X-Reviewer-Id' is missing"));

		verifyNoInteractions(transferReviewFacade);
	}

	@Test
	void blankReviewerHeaderIsBadRequest() throws Exception {
		var id = UUID.randomUUID();
		when(transferReviewFacade.review(eq(id), any(), any()))
				.thenThrow(new BadRequestException("X-Reviewer-Id must be between 1 and 100 characters long"));

		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", id)
						.header("X-Reviewer-Id", "   ")
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Bad request");
	}

	@Test
	void nullActionIsValidationError() throws Exception {
		expectValidationError(mockMvc.perform(post("/api/v1/transfers/{id}/review", UUID.randomUUID())
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"comment\":\"looks fine\"}")), "action");

		verifyNoInteractions(transferReviewFacade);
	}

	@Test
	void unknownActionIsMalformedBody() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", UUID.randomUUID())
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"action\":\"MAYBE\"}")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body");

		verifyNoInteractions(transferReviewFacade);
	}

	@Test
	void tooLongCommentIsValidationError() throws Exception {
		expectValidationError(mockMvc.perform(post("/api/v1/transfers/{id}/review", UUID.randomUUID())
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.REJECT, "a".repeat(501))))),
				"comment");

		verifyNoInteractions(transferReviewFacade);
	}

	@Test
	void invalidTransferIdIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers/not-a-uuid/review")
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null)))),
				HttpStatus.BAD_REQUEST, "bad-request", "Invalid request parameter")
				.andExpect(jsonPath("$.detail").value("Parameter 'transferId' has invalid value 'not-a-uuid'"));

		verifyNoInteractions(transferReviewFacade);
	}

	@Test
	void unknownTransferIsNotFound() throws Exception {
		var id = UUID.randomUUID();
		when(transferReviewFacade.review(eq(id), eq(REVIEWER), any()))
				.thenThrow(new ResourceNotFoundException("Transfer %s not found".formatted(id)));

		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", id)
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null)))),
				HttpStatus.NOT_FOUND, "not-found", "Resource not found");
	}

	@Test
	void repeatedDecisionIsConflict() throws Exception {
		var id = UUID.randomUUID();
		when(transferReviewFacade.review(eq(id), eq(REVIEWER), any()))
				.thenThrow(new ConflictException("Transfer %s is not awaiting manual review".formatted(id)));

		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", id)
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content(json(new ReviewTransferRequest(ReviewAction.APPROVE, null)))),
				HttpStatus.CONFLICT, "conflict", "Conflict");
	}

	@Test
	void malformedReviewBodyIsBadRequest() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/transfers/{id}/review", UUID.randomUUID())
						.header("X-Reviewer-Id", REVIEWER)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"action\":")),
				HttpStatus.BAD_REQUEST, "bad-request", "Malformed request body");

		verifyNoInteractions(transferReviewFacade);
	}

	private String json(Object value) throws Exception {
		return objectMapper.writeValueAsString(value);
	}
}
