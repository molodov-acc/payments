package com.fintech.payments.transfer.service;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Изменение статуса перевода по инициативе фоновой обработки (антифрод, исполнение).
 * Отдельный сервис, потому что такие переходы выполняются в собственной транзакции:
 * транзакция исполнения к моменту фиксации FAILED уже откатилась.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferStatusService {

	private final TransferRepository transferRepository;

	/**
	 * Переводит незавершённый перевод в FAILED.
	 * Для финальных статусов — no-op: повторная доставка события или повторная
	 * попытка исполнения не должна перезаписывать уже принятое решение.
	 */
	@Transactional
	public void markFailed(UUID transferId, String reason) {
		var transfer = transferRepository.findByIdForUpdate(transferId)
				.orElseThrow(() -> new ResourceNotFoundException("Transfer %s not found".formatted(transferId)));

		if (transfer.getStatus().isFinal()) {
			log.info("Transfer {} is already {} — failure reason is not recorded", transferId, transfer.getStatus());
			return;
		}
		transfer.markFailed(reason);
		log.warn("Transfer {} marked as FAILED: {}", transferId, reason);
	}
}
