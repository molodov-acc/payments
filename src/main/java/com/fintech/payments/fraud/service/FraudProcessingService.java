package com.fintech.payments.fraud.service;

import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.service.MeasuredTransferExecutor;
import com.fintech.payments.transfer.service.TransferStatusService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Оркестрация обработки события TransferInitiated: решение -> исполнение.
 *
 * Намеренно НЕ @Transactional. Здесь два независимых шага, каждый со своей
 * транзакцией:
 *   1) решение антифрода + статус перевода (FraudCheckService);
 *   2) движение денег (MeasuredTransferExecutor -> TransferExecutionService)
 *      и, если не удалось, фиксация FAILED (TransferStatusService).
 *
 * Почему не одной транзакцией: RuntimeException из исполнения помечает транзакцию
 * rollback-only, и запись решения тоже откатилась бы. Тогда повторная доставка
 * снова и снова получала бы тот же сбой (например, недостаточно средств),
 * и fraud_checks никогда бы не сохранился.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FraudProcessingService {

	private static final String FRAUD_CHECK_UNIQUE_CONSTRAINT = "uq_fraud_checks_transfer";

	private final FraudCheckService fraudCheckService;
	private final MeasuredTransferExecutor transferExecutor;
	private final TransferStatusService transferStatusService;
	private final PaymentsMetrics metrics;

	public void process(TransferInitiatedEvent event) {
		var decision = evaluate(event);
		if (decision.isEmpty()) {
			return;
		}
		// Решение уже закоммичено (evaluate — отдельная транзакция),
		// поэтому метрика фиксирует результат, а не попытку.
		metrics.fraudDecision(decision.get());
		if (decision.get() == FraudDecision.APPROVE) {
			executeApproved(event.transferId());
		}
	}

	private Optional<FraudDecision> evaluate(TransferInitiatedEvent event) {
		try {
			return fraudCheckService.evaluate(event);
		} catch (DataIntegrityViolationException ex) {
			if (!isFraudCheckRace(ex)) {
				throw ex;
			}
			// Другой консьюмер успел записать решение (rebalance/повторная доставка).
			// Транзакция откатилась; перечитываем уже сохранённое решение.
			log.warn("Concurrent fraud check for transfer {} — reusing stored decision", event.transferId());
			return fraudCheckService.findDecision(event.transferId());
		}
	}

	private void executeApproved(UUID transferId) {
		try {
			transferExecutor.execute(transferId);
			log.info("Transfer {} approved by fraud check and completed", transferId);
		} catch (BusinessRuleException ex) {
			// Бизнес-отказ исполнения (нет денег, счёт заблокирован) ретраить бессмысленно:
			// фиксируем FAILED в отдельной транзакции. Временные сбои (блокировки, БД)
			// не ловим — их обработает retry Kafka (Шаг 8).
			log.warn("Transfer {} approved but execution failed: {}", transferId, ex.getMessage());
			transferStatusService.markFailed(transferId, ex.getMessage());
		}
	}

	private static boolean isFraudCheckRace(DataIntegrityViolationException ex) {
		var message = ex.getMostSpecificCause().getMessage();
		return message != null && message.contains(FRAUD_CHECK_UNIQUE_CONSTRAINT);
	}
}
