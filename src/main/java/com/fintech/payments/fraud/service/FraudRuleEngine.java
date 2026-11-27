package com.fintech.payments.fraud.service;

import com.fintech.payments.fraud.config.FraudRuleProperties;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.transfer.domain.Transfer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Чистые правила антифрода: только вход (перевод + velocity) и выход (решение).
 * Никаких обращений к БД и Kafka — поэтому правила легко покрыть unit-тестами.
 *
 * Порядок важен: сначала самые жёсткие REJECT-правила, затем MANUAL_REVIEW.
 * В reason попадает первое сработавшее правило.
 */
@Component
@RequiredArgsConstructor
public class FraudRuleEngine {

	private final FraudRuleProperties properties;

	public FraudEvaluation evaluate(Transfer transfer, long recentTransfers) {
		var amount = transfer.getAmount();

		if (amount.compareTo(properties.rejectAmountThreshold()) >= 0) {
			return new FraudEvaluation(FraudDecision.REJECT,
					"AMOUNT_ABOVE_REJECT_LIMIT: amount=%s, limit=%s".formatted(
							amount.toPlainString(), properties.rejectAmountThreshold().toPlainString()),
					recentTransfers);
		}
		if (recentTransfers > properties.velocityRejectThreshold()) {
			return new FraudEvaluation(FraudDecision.REJECT,
					"VELOCITY_ABOVE_REJECT_LIMIT: count=%d, limit=%d, window=%s".formatted(
							recentTransfers, properties.velocityRejectThreshold(), properties.velocityWindow()),
					recentTransfers);
		}
		if (amount.compareTo(properties.reviewAmountThreshold()) >= 0) {
			return new FraudEvaluation(FraudDecision.MANUAL_REVIEW,
					"AMOUNT_ABOVE_REVIEW_LIMIT: amount=%s, limit=%s".formatted(
							amount.toPlainString(), properties.reviewAmountThreshold().toPlainString()),
					recentTransfers);
		}
		if (recentTransfers > properties.velocityReviewThreshold()) {
			return new FraudEvaluation(FraudDecision.MANUAL_REVIEW,
					"VELOCITY_ABOVE_REVIEW_LIMIT: count=%d, limit=%d, window=%s".formatted(
							recentTransfers, properties.velocityReviewThreshold(), properties.velocityWindow()),
					recentTransfers);
		}
		return new FraudEvaluation(FraudDecision.APPROVE, "NO_RULES_TRIGGERED", recentTransfers);
	}
}
