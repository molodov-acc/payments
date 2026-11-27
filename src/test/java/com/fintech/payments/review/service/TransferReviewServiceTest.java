package com.fintech.payments.review.service;

import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.review.domain.ReviewAction;
import com.fintech.payments.review.domain.TransferReview;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.review.repository.TransferReviewRepository;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferReviewServiceTest {

	@Mock
	private TransferRepository transferRepository;

	@Mock
	private TransferReviewRepository transferReviewRepository;

	@InjectMocks
	private TransferReviewService transferReviewService;

	@Test
	void decide_approveMovesTransferToPendingAndWritesAudit() {
		var transfer = transfer(TransferStatus.FRAUD_CHECK);
		givenLockedTransfer(transfer);

		transferReviewService.decide(transfer.getId(), "reviewer-1",
				new ReviewTransferRequest(ReviewAction.APPROVE, "looks fine"));

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.PENDING);
		var review = captureSavedReview();
		assertThat(review.getTransferId()).isEqualTo(transfer.getId());
		assertThat(review.getAction()).isEqualTo(ReviewAction.APPROVE);
		assertThat(review.getReviewer()).isEqualTo("reviewer-1");
		assertThat(review.getComment()).isEqualTo("looks fine");
		assertThat(review.getPreviousStatus()).isEqualTo(TransferStatus.FRAUD_CHECK);
	}

	@Test
	void decide_approveWithoutCommentIsAllowed() {
		var transfer = transfer(TransferStatus.FRAUD_CHECK);
		givenLockedTransfer(transfer);

		transferReviewService.decide(transfer.getId(), "reviewer-1",
				new ReviewTransferRequest(ReviewAction.APPROVE, null));

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.PENDING);
		assertThat(captureSavedReview().getComment()).isNull();
	}

	@Test
	void decide_rejectMarksTransferRejectedWithReasonAndAudit() {
		var transfer = transfer(TransferStatus.FRAUD_CHECK);
		givenLockedTransfer(transfer);

		transferReviewService.decide(transfer.getId(), "reviewer-2",
				new ReviewTransferRequest(ReviewAction.REJECT, "suspicious owner"));

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.REJECTED);
		assertThat(transfer.getStatusReason())
				.isEqualTo("MANUAL_REVIEW_REJECT: suspicious owner");
		var review = captureSavedReview();
		assertThat(review.getAction()).isEqualTo(ReviewAction.REJECT);
		assertThat(review.getComment()).isEqualTo("suspicious owner");
	}

	@Test
	void decide_throwsConflictAndWritesNothingWhenTransferIsNotUnderReview() {
		var transfer = transfer(TransferStatus.COMPLETED);
		givenLockedTransfer(transfer);

		assertThatThrownBy(() -> transferReviewService.decide(transfer.getId(), "reviewer-1",
				new ReviewTransferRequest(ReviewAction.APPROVE, null)))
				.isInstanceOf(ConflictException.class)
				.hasMessageContaining("not awaiting manual review");

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.COMPLETED);
		verify(transferReviewRepository, never()).save(any());
	}

	@Test
	void decide_throwsNotFoundWhenTransferIsMissing() {
		var transferId = UUID.randomUUID();
		when(transferRepository.findByIdForUpdate(transferId)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> transferReviewService.decide(transferId, "reviewer-1",
				new ReviewTransferRequest(ReviewAction.APPROVE, null)))
				.isInstanceOf(ResourceNotFoundException.class);

		verifyNoInteractions(transferReviewRepository);
	}

	private void givenLockedTransfer(Transfer transfer) {
		when(transferRepository.findByIdForUpdate(transfer.getId())).thenReturn(Optional.of(transfer));
	}

	private TransferReview captureSavedReview() {
		var captor = ArgumentCaptor.forClass(TransferReview.class);
		verify(transferReviewRepository).save(captor.capture());
		return captor.getValue();
	}

	private static Transfer transfer(TransferStatus status) {
		var transfer = Transfer.initiate(UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("150000.00"), "RUB", "rent");
		transfer.setId(UUID.randomUUID());
		transfer.setCreatedAt(Instant.now());
		transfer.setStatus(status);
		return transfer;
	}
}
