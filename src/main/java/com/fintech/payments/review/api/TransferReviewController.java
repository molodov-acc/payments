package com.fintech.payments.review.api;

import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.review.service.TransferReviewFacade;
import com.fintech.payments.transfer.dto.TransferResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Ручной разбор переводов, попавших в FRAUD_CHECK.
 * X-Reviewer-Id — заглушка identity: значение не проверяется (см. README).
 * Когда появится Spring Security, ревьюер будет браться из SecurityContext.
 */
@RestController
@RequestMapping("/api/v1/transfers")
@RequiredArgsConstructor
public class TransferReviewController {

	private final TransferReviewFacade transferReviewFacade;

	@PostMapping("/{transferId}/review")
	public TransferResponse review(
			@PathVariable UUID transferId,
			@RequestHeader("X-Reviewer-Id") String reviewerId,
			@Valid @RequestBody ReviewTransferRequest request) {
		return transferReviewFacade.review(transferId, reviewerId, request);
	}
}
