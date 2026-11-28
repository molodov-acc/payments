package com.fintech.payments.admin.dlt.dto;

import com.fintech.payments.admin.dlt.domain.DltReplayOutcome;

/**
 * Строка отчёта по одной записи DLT.
 *
 * partition/offset — адрес записи: offset'ы не коммитятся, поэтому адрес стабилен
 * и по нему оператор сопоставляет отчёт с данными в топике.
 * payload в отчёт не попадает: в нём персональные и финансовые данные.
 */
public record DltRecordResult(
		int partition,
		long offset,
		String key,
		DltReplayOutcome outcome,
		String originalTopic,
		String exceptionClass
) {
}
