package com.fintech.payments.transfer.service;

import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.InsufficientFundsException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.PessimisticLockingFailureException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;

/**
 * Декоратор не должен менять поведение исполнения: любое исключение
 * пробрасывается как есть, меняются только метрики.
 */
@ExtendWith(MockitoExtension.class)
class MeasuredTransferExecutorTest {

	@Mock
	private TransferExecutionService transferExecutionService;

	private SimpleMeterRegistry registry;
	private MeasuredTransferExecutor executor;

	@BeforeEach
	void setUp() {
		registry = new SimpleMeterRegistry();
		executor = new MeasuredTransferExecutor(transferExecutionService, new PaymentsMetrics(registry));
	}

	@Test
	void recordsSuccessfulExecution() {
		executor.execute(UUID.randomUUID());

		assertThat(timerCount("success")).isEqualTo(1);
		assertThat(registry.find(PaymentsMetrics.TRANSFER_FAILURES).counter()).isNull();
	}

	@Test
	void recordsInsufficientFundsAsBusinessFailureAndRethrows() {
		var transferId = UUID.randomUUID();
		var failure = new InsufficientFundsException("Insufficient funds on account");
		doThrow(failure).when(transferExecutionService).execute(transferId);

		assertThatThrownBy(() -> executor.execute(transferId)).isSameAs(failure);

		assertThat(timerCount("failed")).isEqualTo(1);
		assertThat(failureCount("insufficient_funds")).isEqualTo(1.0);
	}

	@Test
	void recordsOtherBusinessRuleFailureWithoutInsufficientFundsReason() {
		var transferId = UUID.randomUUID();
		var failure = new BusinessRuleException("Source account is not active");
		doThrow(failure).when(transferExecutionService).execute(transferId);

		assertThatThrownBy(() -> executor.execute(transferId)).isSameAs(failure);

		assertThat(failureCount("business_rule")).isEqualTo(1.0);
		assertThat(registry.find(PaymentsMetrics.TRANSFER_FAILURES)
				.tag("reason", "insufficient_funds").counter()).isNull();
	}

	@Test
	void recordsTechnicalFailureForRetryableErrors() {
		var transferId = UUID.randomUUID();
		var failure = new PessimisticLockingFailureException("lock timeout");
		doThrow(failure).when(transferExecutionService).execute(transferId);

		assertThatThrownBy(() -> executor.execute(transferId)).isSameAs(failure);

		assertThat(timerCount("failed")).isEqualTo(1);
		assertThat(failureCount("technical")).isEqualTo(1.0);
	}

	private long timerCount(String result) {
		return registry.get(PaymentsMetrics.TRANSFER_EXECUTION_TIME)
				.tag("result", result)
				.timer()
				.count();
	}

	private double failureCount(String reason) {
		return registry.get(PaymentsMetrics.TRANSFER_FAILURES)
				.tag("reason", reason)
				.counter()
				.count();
	}
}
