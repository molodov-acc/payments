package com.fintech.payments.review.service;

import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.review.domain.ReviewAction;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.service.MeasuredTransferExecutor;
import com.fintech.payments.transfer.service.TransferService;
import com.fintech.payments.transfer.service.TransferStatusService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Оркестрация ручного разбора. Намеренно НЕ @Transactional: здесь три
 * независимые транзакции, как в FraudProcessingService шага 7:
 *   1) решение ревьюера + аудит (TransferReviewService.decide);
 *   2) движение денег (MeasuredTransferExecutor -> TransferExecutionService);
 *   3) FAILED при бизнес-отказе исполнения (TransferStatusService.markFailed).
 *
 * Если бы всё было одной транзакцией, ошибка исполнения откатила бы аудит,
 * и перевод остался бы в FRAUD_CHECK без следа о решении человека.
 *
 * Отдельный бин нужен технически: вызов @Transactional-метода изнутри того же
 * класса идёт мимо прокси, и граница транзакции не сработала бы.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferReviewFacade {

	private static final int MAX_REVIEWER_LENGTH = 100;

	private final TransferReviewService transferReviewService;
	private final MeasuredTransferExecutor transferExecutor;
	private final TransferStatusService transferStatusService;
	private final TransferService transferService;
	private final PaymentsMetrics metrics;

	public TransferResponse review(UUID transferId, String reviewerHeader, ReviewTransferRequest request) {
		// Дешёвые проверки — до блокировки строки в БД.
		var reviewer = normalizeReviewer(reviewerHeader);
		var normalized = normalize(request);

		transferReviewService.decide(transferId, reviewer, normalized);
		// Решение закоммичено (отдельная транзакция), поэтому метрика —
		// про принятое решение, а не про попытку (409 сюда не доходит).
		metrics.reviewDecision(normalized.action());

		if (normalized.action() == ReviewAction.APPROVE) {
			executeApproved(transferId);
		}

		// Свежее чтение: сущность из транзакции решения detached и устарела
		// (в ней PENDING), а execute() работает в другом persistence context.
		return transferService.getById(transferId);
	}

	private void executeApproved(UUID transferId) {
		try {
			transferExecutor.execute(transferId);
			log.info("Transfer {} approved manually and completed", transferId);
		} catch (BusinessRuleException ex) {
			// Бизнес-отказ (нет денег, счёт не активен) ретраить бессмысленно:
			// фиксируем FAILED отдельной транзакцией. Технические сбои
			// пробрасываем — решение уже закоммичено, перевод останется PENDING
			// до повторного исполнения (reconciler — шаг 12).
			log.warn("Transfer {} approved manually but execution failed: {}", transferId, ex.getMessage());
			transferStatusService.markFailed(transferId, ex.getMessage());
		}
	}

	private static String normalizeReviewer(String header) {
		var reviewer = header == null ? "" : header.trim();
		if (reviewer.isEmpty() || reviewer.length() > MAX_REVIEWER_LENGTH) {
			throw new BadRequestException(
					"X-Reviewer-Id must be between 1 and %d characters long".formatted(MAX_REVIEWER_LENGTH));
		}
		return reviewer;
	}

	private static ReviewTransferRequest normalize(ReviewTransferRequest request) {
		var comment = normalizeComment(request.comment());
		if (request.action() == ReviewAction.REJECT && comment == null) {
			throw new BadRequestException("comment is required when rejecting a transfer");
		}
		return new ReviewTransferRequest(request.action(), comment);
	}

	private static String normalizeComment(String comment) {
		if (comment == null) {
			return null;
		}
		var trimmed = comment.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}
}
