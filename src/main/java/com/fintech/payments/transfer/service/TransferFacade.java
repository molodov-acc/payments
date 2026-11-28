package com.fintech.payments.transfer.service;

import com.fintech.payments.common.dto.PageResponse;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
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
 *
 * Здесь же считается метрика запросов: это граница операции, где уже известен
 * итог (created/replayed) и внутренняя транзакция закоммичена.
 */
@Service
@RequiredArgsConstructor
public class TransferFacade {

	private static final String IDEMPOTENCY_UNIQUE_CONSTRAINT = "uq_idempotency_keys_request_key";

	private final TransferService transferService;
	private final PaymentsMetrics metrics;

	public TransferCreationResult create(String idempotencyKey, CreateTransferRequest request) {
		try {
			return countCreated(transferService.create(idempotencyKey, request));
		} catch (DataIntegrityViolationException ex) {
			if (!isIdempotencyRace(ex)) {
				throw ex;
			}
			// Конкурентный запрос успел вставить тот же ключ.
			// Транзакция откатилась, второй заход найдёт запись и вернёт сохранённый ответ.
			return countCreated(transferService.create(idempotencyKey, request));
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

	/**
	 * Учёт запроса после успешного коммита: откат сюда не доходит,
	 * поэтому метрика означает «результат», а не «попытку».
	 */
	private TransferCreationResult countCreated(TransferCreationResult result) {
		metrics.transferRequested(result.replayed());
		return result;
	}
}
