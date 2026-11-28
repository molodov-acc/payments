package com.fintech.payments.fraud;

import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Асинхронная ветка: событие из Kafka, правила антифрода, решение и статус перевода.
 *
 * Проверяются три исхода на реальных порогах из application.yaml:
 *   - 50 000 меньше порога ручного разбора -> APPROVE -> деньги двигаются;
 *   - 150 000 >= 100 000 -> MANUAL_REVIEW, деньги НЕ двигаются;
 *   - 1 000 000 >= 1 000 000 -> REJECT, деньги НЕ двигаются.
 *
 * Сам факт "деньги не двигаются" проверяется по балансам, а не по отсутствию
 * строк: отсутствие частичного списания — ключевой инвариант банковского перевода.
 */
class FraudFlowIT extends AbstractIntegrationTest {

	private static final String APPROVE_AMOUNT = "50000.00";
	private static final String REVIEW_AMOUNT = "150000.00";
	private static final String REJECT_AMOUNT = "1000000.00";

	@Test
	void smallTransferIsApprovedAndCompleted() {
		var from = createAccount("Alice", "3000000.00");
		var to = createAccount("Bob", "0.00");

		var transferId = createTransfer(from, to, APPROVE_AMOUNT, newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(fraudDecision(transferId)).isEqualTo("APPROVE");
		assertThat(fraudReason(transferId)).isEqualTo("NO_RULES_TRIGGERED");
		assertThat(fraudCheckCount(transferId)).isEqualTo(1);
		assertThat(readBalance(from)).isEqualByComparingTo("2950000.00");
		assertThat(readBalance(to)).isEqualByComparingTo("50000.00");
	}

	@Test
	void amountAboveReviewLimitWaitsForManualReviewWithoutMovingMoney() {
		var from = createAccount("Alice", "3000000.00");
		var to = createAccount("Bob", "0.00");

		var transferId = createTransfer(from, to, REVIEW_AMOUNT, newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.FRAUD_CHECK);
		assertThat(fraudDecision(transferId)).isEqualTo("MANUAL_REVIEW");
		assertThat(fraudReason(transferId)).startsWith("AMOUNT_ABOVE_REVIEW_LIMIT");
		assertThat(readBalance(from)).isEqualByComparingTo("3000000.00");
		assertThat(readBalance(to)).isEqualByComparingTo("0.00");
	}

	@Test
	void amountAboveRejectLimitIsRejected() {
		var from = createAccount("Alice", "3000000.00");
		var to = createAccount("Bob", "0.00");

		var transferId = createTransfer(from, to, REJECT_AMOUNT, newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.REJECTED);
		assertThat(fraudDecision(transferId)).isEqualTo("REJECT");
		assertThat(fraudReason(transferId)).startsWith("AMOUNT_ABOVE_REJECT_LIMIT");
		assertThat(statusReason(transferId)).startsWith("AMOUNT_ABOVE_REJECT_LIMIT");
		assertThat(readBalance(from)).isEqualByComparingTo("3000000.00");
		assertThat(readBalance(to)).isEqualByComparingTo("0.00");
	}

	private String fraudDecision(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT decision FROM fraud_checks WHERE transfer_id = ?", String.class, transferId);
	}

	private String fraudReason(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT reason FROM fraud_checks WHERE transfer_id = ?", String.class, transferId);
	}

	private Integer fraudCheckCount(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT count(*) FROM fraud_checks WHERE transfer_id = ?", Integer.class, transferId);
	}

	private String statusReason(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT status_reason FROM transfers WHERE id = ?", String.class, transferId);
	}
}
