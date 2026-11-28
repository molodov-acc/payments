package com.fintech.payments.transfer.service;

import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.InsufficientFundsException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Декоратор исполнения перевода: замеряет время и считает бизнес-отказы.
 *
 * Почему таймер здесь, а не в TransferExecutionService.execute:
 * @Transactional — это прокси, коммит происходит после возврата из метода.
 * Замер внутри метода не увидел бы commit/flush, то есть самую дорогую часть
 * операции с блокировками. Декоратор вызывается снаружи прокси и меряет
 * полный цикл, включая коммит.
 *
 * Исключения не глотаются: бизнес-отказ по-прежнему обрабатывают фасады
 * (markFailed), технический — Kafka retry/DLT. Здесь только учёт.
 */
@Component
@RequiredArgsConstructor
public class MeasuredTransferExecutor {

	static final String RESULT_SUCCESS = "success";
	static final String RESULT_FAILED = "failed";

	static final String REASON_INSUFFICIENT_FUNDS = "insufficient_funds";
	static final String REASON_BUSINESS_RULE = "business_rule";
	static final String REASON_TECHNICAL = "technical";

	private final TransferExecutionService transferExecutionService;
	private final PaymentsMetrics metrics;

	public void execute(UUID transferId) {
		var startedAt = System.nanoTime();
		try {
			transferExecutionService.execute(transferId);
			metrics.transferExecutionFinished(elapsedSince(startedAt), RESULT_SUCCESS);
		} catch (InsufficientFundsException ex) {
			recordFailure(startedAt, REASON_INSUFFICIENT_FUNDS);
			throw ex;
		} catch (BusinessRuleException ex) {
			recordFailure(startedAt, REASON_BUSINESS_RULE);
			throw ex;
		} catch (RuntimeException ex) {
			// Технический сбой (БД, блокировки): Kafka повторит сообщение,
			// поэтому маппим только в тег и пробрасываем дальше.
			recordFailure(startedAt, REASON_TECHNICAL);
			throw ex;
		}
	}

	private void recordFailure(long startedAt, String reason) {
		metrics.transferExecutionFinished(elapsedSince(startedAt), RESULT_FAILED);
		metrics.transferFailure(reason);
	}

	private static Duration elapsedSince(long startedAt) {
		return Duration.ofNanos(System.nanoTime() - startedAt);
	}
}
