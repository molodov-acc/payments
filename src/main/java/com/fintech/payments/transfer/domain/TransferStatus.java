package com.fintech.payments.transfer.domain;

/**
 * Жизненный цикл перевода:
 *
 * PENDING      — создан, ожидает антифрод-проверки (деньги ещё не двигались);
 * FRAUD_CHECK  — антифрод вернул MANUAL_REVIEW, ждём ручного разбора;
 * COMPLETED    — исполнен, деньги списаны и зачислены;
 * REJECTED     — отклонён антифродом;
 * FAILED       — исполнение не удалось (например, недостаточно средств на момент списания).
 */
public enum TransferStatus {
	PENDING,
	FRAUD_CHECK,
	COMPLETED,
	REJECTED,
	FAILED;

	/**
	 * Финальные статусы: перевод уже не изменится.
	 * Повторная обработка события или повторное исполнение для них — no-op.
	 */
	public boolean isFinal() {
		return this == COMPLETED || this == REJECTED || this == FAILED;
	}
}

