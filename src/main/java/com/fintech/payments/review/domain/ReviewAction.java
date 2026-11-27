package com.fintech.payments.review.domain;

/**
 * Решение ревьюера по переводу, попавшему в FRAUD_CHECK.
 * APPROVE — деньги двигает существующий TransferExecutionService.execute;
 * REJECT — перевод отклонён, деньги остаются на счёте.
 */
public enum ReviewAction {
	APPROVE,
	REJECT
}
