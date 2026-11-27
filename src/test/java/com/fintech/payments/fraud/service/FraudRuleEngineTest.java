package com.fintech.payments.fraud.service;

import com.fintech.payments.fraud.config.FraudRuleProperties;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.transfer.domain.Transfer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FraudRuleEngineTest {

	private final FraudRuleEngine engine = new FraudRuleEngine(new FraudRuleProperties(
			Duration.ofMinutes(5), 5, 10,
			new BigDecimal("100000.00"), new BigDecimal("1000000.00")));

	@Test
	void approvesSmallTransferWithinVelocityLimit() {
		var evaluation = engine.evaluate(transfer("500.00"), 1);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.APPROVE);
		assertThat(evaluation.reason()).isEqualTo("NO_RULES_TRIGGERED");
		assertThat(evaluation.velocityCount()).isEqualTo(1);
	}

	@Test
	void sendsAmountAtReviewLimitToManualReview() {
		var evaluation = engine.evaluate(transfer("100000.00"), 1);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.MANUAL_REVIEW);
		assertThat(evaluation.reason()).contains("AMOUNT_ABOVE_REVIEW_LIMIT");
	}

	@Test
	void rejectsAmountAtRejectLimit() {
		var evaluation = engine.evaluate(transfer("1000000.00"), 1);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.REJECT);
		assertThat(evaluation.reason()).contains("AMOUNT_ABOVE_REJECT_LIMIT");
	}

	@Test
	void sendsTransferAboveVelocityReviewLimitToManualReview() {
		var evaluation = engine.evaluate(transfer("10.00"), 6);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.MANUAL_REVIEW);
		assertThat(evaluation.reason()).contains("VELOCITY_ABOVE_REVIEW_LIMIT");
		assertThat(evaluation.velocityCount()).isEqualTo(6);
	}

	@Test
	void rejectsTransferAboveVelocityRejectLimit() {
		var evaluation = engine.evaluate(transfer("10.00"), 11);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.REJECT);
		assertThat(evaluation.reason()).contains("VELOCITY_ABOVE_REJECT_LIMIT");
	}

	@Test
	void amountRejectWinsOverVelocityReview() {
		var evaluation = engine.evaluate(transfer("2000000.00"), 7);

		assertThat(evaluation.decision()).isEqualTo(FraudDecision.REJECT);
		assertThat(evaluation.reason()).contains("AMOUNT_ABOVE_REJECT_LIMIT");
	}

	private static Transfer transfer(String amount) {
		return Transfer.initiate(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal(amount), "RUB", null);
	}
}
