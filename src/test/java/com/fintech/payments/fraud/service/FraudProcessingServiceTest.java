package com.fintech.payments.fraud.service;

import com.fintech.payments.common.exception.InsufficientFundsException;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.service.MeasuredTransferExecutor;
import com.fintech.payments.transfer.service.TransferStatusService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FraudProcessingServiceTest {

	@Mock
	private FraudCheckService fraudCheckService;

	@Mock
	private MeasuredTransferExecutor transferExecutor;

	@Mock
	private TransferStatusService transferStatusService;

	@Mock
	private PaymentsMetrics paymentsMetrics;

	@InjectMocks
	private FraudProcessingService fraudProcessingService;

	@Test
	void process_executesTransferWhenApproved() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.of(FraudDecision.APPROVE));

		fraudProcessingService.process(event);

		verify(paymentsMetrics).fraudDecision(FraudDecision.APPROVE);
		verify(transferExecutor).execute(event.transferId());
		verifyNoInteractions(transferStatusService);
	}

	@Test
	void process_doesNotExecuteTransferForManualReview() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.of(FraudDecision.MANUAL_REVIEW));

		fraudProcessingService.process(event);

		verify(paymentsMetrics).fraudDecision(FraudDecision.MANUAL_REVIEW);
		verifyNoInteractions(transferExecutor, transferStatusService);
	}

	@Test
	void process_doesNotExecuteTransferWhenRejected() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.of(FraudDecision.REJECT));

		fraudProcessingService.process(event);

		verify(paymentsMetrics).fraudDecision(FraudDecision.REJECT);
		verifyNoInteractions(transferExecutor, transferStatusService);
	}

	@Test
	void process_doesNothingWhenThereIsNothingToEvaluate() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.empty());

		fraudProcessingService.process(event);

		verifyNoInteractions(transferExecutor, transferStatusService, paymentsMetrics);
	}

	@Test
	void process_marksTransferFailedOnBusinessFailure() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.of(FraudDecision.APPROVE));
		var failure = new InsufficientFundsException("Insufficient funds on account");
		doThrow(failure).when(transferExecutor).execute(event.transferId());

		fraudProcessingService.process(event);

		verify(transferStatusService).markFailed(event.transferId(), failure.getMessage());
	}

	@Test
	void process_rethrowsTechnicalFailureForKafkaRetry() {
		var event = event();
		when(fraudCheckService.evaluate(event)).thenReturn(Optional.of(FraudDecision.APPROVE));
		doThrow(new PessimisticLockingFailureException("lock timeout"))
				.when(transferExecutor).execute(event.transferId());

		assertThatThrownBy(() -> fraudProcessingService.process(event))
				.isInstanceOf(PessimisticLockingFailureException.class);

		verify(transferStatusService, never()).markFailed(any(), any());
	}

	@Test
	void process_reusesStoredDecisionWhenConcurrentConsumerWonTheRace() {
		var event = event();
		var race = new DataIntegrityViolationException("insert failed",
				new RuntimeException("duplicate key value violates unique constraint \"uq_fraud_checks_transfer\""));
		when(fraudCheckService.evaluate(event)).thenThrow(race);
		when(fraudCheckService.findDecision(event.transferId())).thenReturn(Optional.of(FraudDecision.APPROVE));

		fraudProcessingService.process(event);

		verify(paymentsMetrics).fraudDecision(FraudDecision.APPROVE);
		verify(transferExecutor).execute(event.transferId());
	}

	@Test
	void process_rethrowsOtherIntegrityViolations() {
		var event = event();
		var violation = new DataIntegrityViolationException("insert failed",
				new RuntimeException("violates foreign key constraint \"fk_fraud_checks_transfer\""));
		when(fraudCheckService.evaluate(event)).thenThrow(violation);

		assertThatThrownBy(() -> fraudProcessingService.process(event)).isSameAs(violation);
		verifyNoInteractions(transferExecutor, transferStatusService, paymentsMetrics);
	}

	private static TransferInitiatedEvent event() {
		return new TransferInitiatedEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("100.00"), "RUB", Instant.now());
	}
}
