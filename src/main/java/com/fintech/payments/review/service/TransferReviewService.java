package com.fintech.payments.review.service;

import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.review.domain.TransferReview;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.review.repository.TransferReviewRepository;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Транзакционная часть ручного разбора: решение ревьюера и запись аудита
 * коммитятся вместе. Исполнение перевода сюда НЕ входит — оно выполняется
 * отдельной транзакцией в TransferReviewFacade. Иначе ошибка исполнения
 * откатила бы аудит, и решение человека исчезло бы из истории.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferReviewService {

	private final TransferRepository transferRepository;
	private final TransferReviewRepository transferReviewRepository;

	/**
	 * Блокирует перевод, проверяет, что он действительно ждёт разбора,
	 * пишет append-only аудит и переводит статус.
	 *
	 * PESSIMISTIC_WRITE + guard статуса: два одновременных решения
	 * выстраиваются в очередь, второе увидит уже изменённый статус
	 * и получит 409. UNIQUE(transfer_id) — страховка на уровне БД.
	 */
	@Transactional
	public void decide(UUID transferId, String reviewer, ReviewTransferRequest request) {
		var transfer = transferRepository.findByIdForUpdate(transferId)
				.orElseThrow(() -> new ResourceNotFoundException("Transfer %s not found".formatted(transferId)));

		if (transfer.getStatus() != TransferStatus.FRAUD_CHECK) {
			throw new ConflictException("Transfer %s is not awaiting manual review (status: %s)"
					.formatted(transferId, transfer.getStatus()));
		}

		var previousStatus = transfer.getStatus();
		transferReviewRepository.save(TransferReview.record(
				transfer.getId(), request.action(), reviewer, request.comment(), previousStatus));

		switch (request.action()) {
			// Одобрение человеком — это тот же PENDING, из которого стартует
			// автоматически одобренный перевод: контракт execute() не меняем.
			case APPROVE -> transfer.approveManually();
			case REJECT -> transfer.reject(rejectReason(request.comment()));
		}

		log.info("Transfer {} manually {} by reviewer {}", transferId, request.action(), reviewer);
	}

	/**
	 * Код причины в стиле антифрода: status_reason читается без join'а,
	 * полный комментарий и автор остаются в transfer_reviews.
	 */
	private static String rejectReason(String comment) {
		return comment == null ? "MANUAL_REVIEW_REJECT" : "MANUAL_REVIEW_REJECT: " + comment;
	}
}
