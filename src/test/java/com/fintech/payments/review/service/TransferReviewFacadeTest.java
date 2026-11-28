package com.fintech.payments.review.service;

import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.InsufficientFundsException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.review.domain.ReviewAction;
import com.fintech.payments.review.dto.ReviewTransferRequest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.service.MeasuredTransferExecutor;
import com.fintech.payments.transfer.service.TransferService;
import com.fintech.payments.transfer.service.TransferStatusService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.PessimisticLockingFailureException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferReviewFacadeTest {

	private static final String REVIEWER = "reviewer-1";

	@Mock
	private TransferReviewService transferReviewService;

	@Mock
	private MeasuredTransferExecutor transferExecutor;

	@Mock
	private TransferStatusService transferStatusService;

	@Mock
	private TransferService transferService;

	@Mock
	private PaymentsMetrics paymentsMetrics;

	@InjectMocks
	private TransferReviewFacade transferReviewFacade;

	@Test
	void review_approveExecutesTransferAndReturnsFreshState() {
		var transferId = UUID.randomUUID();
		var completed = response(transferId, TransferStatus.COMPLETED);
		when(transferService.getById(transferId)).thenReturn(completed);

		var result = transferReviewFacade.review(transferId, "  reviewer-1  ",
				new ReviewTransferRequest(ReviewAction.APPROVE, "  looks fine  "));

		assertThat(result).isSameAs(completed);
		var captor = ArgumentCaptor.forClass(ReviewTransferRequest.class);
		verify(transferReviewService).decide(eq(transferId), eq(REVIEWER), captor.capture());
		assertThat(captor.getValue().action()).isEqualTo(ReviewAction.APPROVE);
		assertThat(captor.getValue().comment()).isEqualTo("looks fine");
		verify(paymentsMetrics).reviewDecision(ReviewAction.APPROVE);
		verify(transferExecutor).execute(transferId);
		verifyNoInteractions(transferStatusService);
	}

	@Test
	void review_approveNormalizesBlankCommentToNull() {
		var transferId = UUID.randomUUID();
		when(transferService.getById(transferId)).thenReturn(response(transferId, TransferStatus.COMPLETED));

		transferReviewFacade.review(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.APPROVE, "   "));

		var captor = ArgumentCaptor.forClass(ReviewTransferRequest.class);
		verify(transferReviewService).decide(any(), any(), captor.capture());
		assertThat(captor.getValue().comment()).isNull();
	}

	@Test
	void review_rejectDoesNotMoveMoneyAndReturnsFreshState() {
		var transferId = UUID.randomUUID();
		var rejected = response(transferId, TransferStatus.REJECTED);
		when(transferService.getById(transferId)).thenReturn(rejected);

		var result = transferReviewFacade.review(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.REJECT, "suspicious owner"));

		assertThat(result).isSameAs(rejected);
		verify(transferReviewService).decide(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.REJECT, "suspicious owner"));
		verify(paymentsMetrics).reviewDecision(ReviewAction.REJECT);
		verifyNoInteractions(transferExecutor, transferStatusService);
	}

	@Test
	void review_marksFailedWhenApprovedExecutionViolatesBusinessRule() {
		var transferId = UUID.randomUUID();
		var failure = new InsufficientFundsException("Insufficient funds on account");
		when(transferService.getById(transferId)).thenReturn(response(transferId, TransferStatus.FAILED));
		doThrow(failure).when(transferExecutor).execute(transferId);

		var result = transferReviewFacade.review(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.APPROVE, null));

		assertThat(result.status()).isEqualTo(TransferStatus.FAILED);
		verify(transferStatusService).markFailed(transferId, failure.getMessage());
	}

	@Test
	void review_rethrowsTechnicalFailureForClientRetry() {
		var transferId = UUID.randomUUID();
		doThrow(new PessimisticLockingFailureException("lock timeout"))
				.when(transferExecutor).execute(transferId);

		assertThatThrownBy(() -> transferReviewFacade.review(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.APPROVE, null)))
				.isInstanceOf(PessimisticLockingFailureException.class);

		verify(transferStatusService, never()).markFailed(any(), any());
		verify(transferService, never()).getById(any());
	}

	@Test
	void review_rejectsBlankReviewerBeforeTouchingTheDatabase() {
		var transferId = UUID.randomUUID();

		assertThatThrownBy(() -> transferReviewFacade.review(transferId, "   ",
				new ReviewTransferRequest(ReviewAction.APPROVE, null)))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("X-Reviewer-Id");

		verifyNoInteractions(transferReviewService, transferExecutor,
				transferStatusService, transferService, paymentsMetrics);
	}

	@Test
	void review_rejectsReviewerLongerThanColumn() {
		var tooLong = "r".repeat(101);

		assertThatThrownBy(() -> transferReviewFacade.review(UUID.randomUUID(), tooLong,
				new ReviewTransferRequest(ReviewAction.APPROVE, null)))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("X-Reviewer-Id");

		verifyNoInteractions(transferReviewService);
	}

	@Test
	void review_requiresCommentForReject() {
		var transferId = UUID.randomUUID();

		assertThatThrownBy(() -> transferReviewFacade.review(transferId, REVIEWER,
				new ReviewTransferRequest(ReviewAction.REJECT, "   ")))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("comment is required");

		verifyNoInteractions(transferReviewService, transferExecutor,
				transferStatusService, transferService, paymentsMetrics);
	}

	private static TransferResponse response(UUID id, TransferStatus status) {
		return new TransferResponse(id, UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("150000.00"), "RUB", status, "rent", null, Instant.now());
	}
}
