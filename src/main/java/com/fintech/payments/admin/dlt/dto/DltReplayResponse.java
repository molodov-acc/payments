package com.fintech.payments.admin.dlt.dto;

import java.util.List;

/**
 * Отчёт о прогоне replay — единственный результат, который видит оператор.
 *
 * Счётчики намеренно избыточны: replayed (реально опубликовано) и wouldReplay
 * (dry-run) не смешиваются, а skipped+failed объясняют, почему scanned > replayed.
 * truncated=true — в DLT остались записи за пределами limit.
 */
public record DltReplayResponse(
		boolean dryRun,
		int scanned,
		int replayed,
		int wouldReplay,
		int skipped,
		int failed,
		boolean truncated,
		List<DltRecordResult> records
) {
}
