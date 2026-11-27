package com.fintech.payments.fraud.domain;

/**
 * Решение антифрод-проверки.
 *
 * APPROVE       — перевод можно исполнять (деньги двигает TransferExecutionService);
 * MANUAL_REVIEW — автоматических правил недостаточно, перевод ждёт ручного разбора;
 * REJECT        — перевод отклонён, деньги не двигаются.
 */
public enum FraudDecision {
	APPROVE,
	MANUAL_REVIEW,
	REJECT
}
