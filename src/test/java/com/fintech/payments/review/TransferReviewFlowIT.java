package com.fintech.payments.review;

import com.fintech.payments.review.domain.ReviewAction;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ручной разбор на реальной инфраструктуре.
 *
 * Здесь важно не только "какой статус вернулся", но и побочные эффекты:
 *   - approve двигает деньги РОВНО один раз (аудит + UNIQUE(transfer_id));
 *   - повторное решение -> 409, а не тихий no-op;
 *   - reject не двигает деньги и сохраняет причину;
 *   - невалидное решение не оставляет строк аудита.
 */
class TransferReviewFlowIT extends AbstractIntegrationTest {

	private static final String REVIEWER = "reviewer-7";

	private record PendingTransfer(UUID transferId, UUID fromAccountId, UUID toAccountId) {
	}

	@Test
	void approveExecutesTransferAndWritesAudit() throws Exception {
		var pending = awaitingTransfer();

		var result = review(pending.transferId(), new ReviewTransferRequest(ReviewAction.APPROVE, null))
				.andExpect(status().isOk())
				.andReturn();

		assertThat(read(result, TransferResponse.class).status()).isEqualTo(TransferStatus.COMPLETED);
		assertThat(readBalance(pending.fromAccountId())).isEqualByComparingTo("2850000.00");
		assertThat(readBalance(pending.toAccountId())).isEqualByComparingTo("150000.00");

		var reviews = reviewRows(pending.transferId());
		assertThat(reviews).hasSize(1);
		assertThat(reviews.getFirst())
				.containsEntry("action", "APPROVE")
				.containsEntry("reviewer", REVIEWER)
				.containsEntry("previous_status", "FRAUD_CHECK");
	}

	@Test
	void secondApproveIsConflictAndMoneyMovesOnce() throws Exception {
		var pending = awaitingTransfer();
		review(pending.transferId(), new ReviewTransferRequest(ReviewAction.APPROVE, null))
				.andExpect(status().isOk());

		review(pending.transferId(), new ReviewTransferRequest(ReviewAction.APPROVE, null))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.type").value("https://api.payments.local/errors/conflict"));

		assertThat(readBalance(pending.fromAccountId())).isEqualByComparingTo("2850000.00");
		assertThat(readBalance(pending.toAccountId())).isEqualByComparingTo("150000.00");
		assertThat(reviewRows(pending.transferId())).hasSize(1);
	}

	@Test
	void rejectKeepsMoneyAndStoresReason() throws Exception {
		var pending = awaitingTransfer();

		var result = review(pending.transferId(),
				new ReviewTransferRequest(ReviewAction.REJECT, "Suspicious activity"))
				.andExpect(status().isOk())
				.andReturn();

		assertThat(read(result, TransferResponse.class).status()).isEqualTo(TransferStatus.REJECTED);
		assertThat(statusReason(pending.transferId()))
				.isEqualTo("MANUAL_REVIEW_REJECT: Suspicious activity");
		assertThat(readBalance(pending.fromAccountId())).isEqualByComparingTo("3000000.00");
		assertThat(readBalance(pending.toAccountId())).isEqualByComparingTo("0.00");
		assertThat(reviewRows(pending.transferId())).hasSize(1);
	}

	@Test
	void rejectWithoutCommentIsBadRequestAndLeavesNoAudit() throws Exception {
		var pending = awaitingTransfer();

		review(pending.transferId(), new ReviewTransferRequest(ReviewAction.REJECT, null))
				.andExpect(status().isBadRequest());

		assertThat(readTransferStatus(pending.transferId())).isEqualTo(TransferStatus.FRAUD_CHECK);
		assertThat(reviewRows(pending.transferId())).isEmpty();
		assertThat(readBalance(pending.fromAccountId())).isEqualByComparingTo("3000000.00");
	}

	@Test
	void reviewWithoutReviewerHeaderIsBadRequest() throws Exception {
		var pending = awaitingTransfer();

		mockMvc.perform(post("/api/v1/transfers/{transferId}/review", pending.transferId())
						.contentType(MediaType.APPLICATION_JSON)
						.content(objectMapper.writeValueAsString(
								new ReviewTransferRequest(ReviewAction.APPROVE, null))))
				.andExpect(status().isBadRequest());

		assertThat(readTransferStatus(pending.transferId())).isEqualTo(TransferStatus.FRAUD_CHECK);
	}

	@Test
	void reviewOfCompletedTransferIsConflict() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var transferId = createTransfer(from, to, "100.00", newIdempotencyKey());
		awaitTransferStatus(transferId, TransferStatus.COMPLETED);

		review(transferId, new ReviewTransferRequest(ReviewAction.APPROVE, null))
				.andExpect(status().isConflict());

		assertThat(reviewRows(transferId)).isEmpty();
	}

	/**
	 * 150 000 >= порога ручного разбора: консьюмер переводит перевод в FRAUD_CHECK
	 * и деньги не двигает — это стартовое состояние для сценариев разбора.
	 */
	private PendingTransfer awaitingTransfer() {
		var from = createAccount("Alice", "3000000.00");
		var to = createAccount("Bob", "0.00");
		var transferId = createTransfer(from, to, "150000.00", newIdempotencyKey());
		awaitTransferStatus(transferId, TransferStatus.FRAUD_CHECK);
		return new PendingTransfer(transferId, from, to);
	}

	private ResultActions review(UUID transferId, ReviewTransferRequest request) {
		try {
			return mockMvc.perform(post("/api/v1/transfers/{transferId}/review", transferId)
					.header("X-Reviewer-Id", REVIEWER)
					.contentType(MediaType.APPLICATION_JSON)
					.content(objectMapper.writeValueAsString(request)));
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot call POST /api/v1/transfers/{id}/review", ex);
		}
	}

	private List<Map<String, Object>> reviewRows(UUID transferId) {
		return jdbcTemplate.queryForList("""
				SELECT action, reviewer, previous_status
				FROM transfer_reviews
				WHERE transfer_id = ?
				ORDER BY created_at
				""", transferId);
	}

	private String statusReason(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT status_reason FROM transfers WHERE id = ?", String.class, transferId);
	}
}
