package com.fintech.payments.idempotency.service;

import com.fintech.payments.idempotency.domain.IdempotencyRecord;
import com.fintech.payments.idempotency.repository.IdempotencyRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class IdempotencyService {

	private final IdempotencyRecordRepository idempotencyRecordRepository;

	public Optional<IdempotencyRecord> findByKey(String requestKey) {
		return idempotencyRecordRepository.findByRequestKey(requestKey);
	}

	/**
	 * Вызывается внутри транзакции перевода: запись ключа и сам перевод коммитятся атомарно.
	 */
	public IdempotencyRecord storeCompleted(String requestKey, String requestHash, int responseStatus,
											String responseBody, UUID transferId) {
		return idempotencyRecordRepository.save(
				IdempotencyRecord.completed(requestKey, requestHash, responseStatus, responseBody, transferId));
	}
}
