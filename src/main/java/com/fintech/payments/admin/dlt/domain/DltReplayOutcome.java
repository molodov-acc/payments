package com.fintech.payments.admin.dlt.domain;

/**
 * Исход обработки одной записи DLT. Значения уходят в отчёт и в тег метрики,
 * поэтому набор фиксированный: ни текста исключения, ни ключа в тег не попадает.
 *
 * REPLAYED                 — запись опубликована в исходный топик;
 * WOULD_REPLAY             — dry-run: запись была бы опубликована;
 * SKIPPED_MALFORMED        — payload не является TransferInitiatedEvent (в топик не возвращаем:
 *                            иначе битый JSON ходил бы по кругу DLT -> replay -> DLT);
 * SKIPPED_UNROUTABLE_TOPIC — kafka_dlt-original-topic не из whitelist;
 * SEND_FAILED              — брокер не подтвердил публикацию.
 */
public enum DltReplayOutcome {
	REPLAYED,
	WOULD_REPLAY,
	SKIPPED_MALFORMED,
	SKIPPED_UNROUTABLE_TOPIC,
	SEND_FAILED
}
