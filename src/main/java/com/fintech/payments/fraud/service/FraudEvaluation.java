package com.fintech.payments.fraud.service;

import com.fintech.payments.fraud.domain.FraudDecision;

/**
 * Результат применения правил: решение + объяснение + наблюдаемая velocity.
 * Объяснение сохраняется в fraud_checks.reason — по нему разбирают инциденты.
 */
public record FraudEvaluation(FraudDecision decision, String reason, long velocityCount) {
}
