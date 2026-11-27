package com.fintech.payments.fraud.service;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.fraud.config.FraudRuleProperties;
import com.fintech.payments.fraud.domain.FraudCheck;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.fraud.repository.FraudCheckRepository;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * Антифрод-проверка одного перевода. Решение и смена статуса перевода
 * коммитятся одной транзакцией: не бывает строки в fraud_checks без статуса
 * и наоборот.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FraudCheckService {

	private final FraudCheckRepository fraudCheckRepository;
	private final TransferRepository transferRepository;
	private final FraudRuleEngine fraudRuleEngine;
	private final FraudRuleProperties properties;

	/**
	 * Оценивает перевод и фиксирует решение.
	 *
	 * Идемпотентность: если решение по переводу уже есть, возвращаем его и ничего
	 * не меняем — повторная доставка события из Kafka безопасна.
	 * Пустой Optional означает "проверять нечего" (перевод уже в финальном статусе).
	 *
	 * APPROVE не меняет статус: деньги двигает TransferProcessingService
	 * отдельной транзакцией (если бы движение денег было здесь, ошибка исполнения
	 * откатила бы и запись о решении, и повтор всегда давал бы тот же сбой).
	 */
	@Transactional
	public Optional<FraudDecision> evaluate(TransferInitiatedEvent event) {
		var existing = fraudCheckRepository.findByTransferId(event.transferId());
		if (existing.isPresent()) {
			log.info("Fraud check for transfer {} already exists: {} — skipping",
					event.transferId(), existing.get().getDecision());
			return Optional.of(existing.get().getDecision());
		}

		var transfer = transferRepository.findById(event.transferId())
				.orElseThrow(() -> new ResourceNotFoundException(
						"Transfer %s not found".formatted(event.transferId())));

		if (transfer.getStatus() != TransferStatus.PENDING) {
			// Например, событие из старого топика: перевод уже исполнен синхронно.
			log.warn("Transfer {} is {} — fraud check skipped", transfer.getId(), transfer.getStatus());
			return Optional.empty();
		}

		var recentTransfers = countRecentTransfers(transfer);
		var evaluation = fraudRuleEngine.evaluate(transfer, recentTransfers);

		fraudCheckRepository.save(FraudCheck.record(
				transfer.getId(), evaluation.decision(), evaluation.reason(), evaluation.velocityCount()));

		switch (evaluation.decision()) {
			case REJECT -> transfer.reject(evaluation.reason());
			case MANUAL_REVIEW -> transfer.markUnderReview();
			// APPROVE: статус остаётся PENDING, исполнение — следующим шагом.
			case APPROVE -> {
			}
		}

		log.info("Fraud decision for transfer {}: {} ({})", transfer.getId(), evaluation.decision(), evaluation.reason());
		return Optional.of(evaluation.decision());
	}

	@Transactional(readOnly = true)
	public Optional<FraudDecision> findDecision(UUID transferId) {
		return fraudCheckRepository.findByTransferId(transferId).map(FraudCheck::getDecision);
	}

	/**
	 * Окно velocity считается от времени создания перевода, а не от "сейчас":
	 * решение не зависит от того, насколько поздно событие доехало до консьюмера.
	 */
	private long countRecentTransfers(Transfer transfer) {
		var windowStart = transfer.getCreatedAt().minus(properties.velocityWindow());
		return transferRepository.countInitiatedBetween(
				transfer.getFromAccountId(), windowStart, transfer.getCreatedAt());
	}
}
