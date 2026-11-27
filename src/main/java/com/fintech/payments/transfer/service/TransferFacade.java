package com.fintech.payments.transfer.service;

import com.fintech.payments.common.dto.PageResponse;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Оркестрация идемпотентности. Намеренно НЕ @Transactional:
 * при гонке двух одинаковых запросов нужно поймать нарушение unique-констрейнта
 * после отката внутренней транзакции и повторить чтение.
 */
@Service
@RequiredArgsConstructor
public class TransferFacade {

	private static final String IDEMPOTENCY_UNIQUE_CONSTRAINT = "uq_idempotency_keys_request_key";

	private final TransferService transferService;

	public TransferCreationResult create(String idempotencyKey, CreateTransferRequest request) {
		try {
			return transferService.create(idempotencyKey, request);
		} catch (DataIntegrityViolationException ex) {
			if (!isIdempotencyRace(ex)) {
				throw ex;
			}
			// Конкурентный запрос успел вставить тот же ключ.
			// Транзакция откатилась, второй заход найдёт запись и вернёт сохранённый ответ.
			return transferService.create(idempotencyKey, request);
		}
	}

	public TransferResponse getById(UUID id) {
		return transferService.getById(id);
	}

	/**
	 * Единая точка входа контроллера: пагинация и валидация параметров
	 * живут в TransferService.search.
	 */
	public PageResponse<TransferResponse> list(TransferStatus status, int page, int size) {
		return transferService.search(status, page, size);
	}

	private static boolean isIdempotencyRace(DataIntegrityViolationException ex) {
		var message = ex.getMostSpecificCause().getMessage();
		return message != null && message.contains(IDEMPOTENCY_UNIQUE_CONSTRAINT);
	}
}
