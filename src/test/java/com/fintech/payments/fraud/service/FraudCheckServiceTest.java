package com.fintech.payments.fraud.service;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.fraud.config.FraudRuleProperties;
import com.fintech.payments.fraud.domain.FraudCheck;
import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.fraud.repository.FraudCheckRepository;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Duration;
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
class FraudCheckServiceTest {

	private static final Instant CREATED_AT = Instant.parse("2026-11-28T10:00:00Z");

	@Mock
	private FraudCheckRepository fraudCheckRepository;

	@Mock
	private TransferRepository transferRepository;

	private FraudRuleProperties properties;
	private FraudCheckService fraudCheckService;

	@BeforeEach
	void setUp() {
		properties = new FraudRuleProperties(Duration.ofMinutes(5), 5, 10,
				new BigDecimal("100000.00"), new BigDecimal("1000000.00"));
		fraudCheckService = new FraudCheckService(
				fraudCheckRepository, transferRepository, new FraudRuleEngine(properties), properties);
	}

	@Test
	void evaluate_approvesTransferAndKeepsItPending() {
		var transfer = transfer("100.00");
		givenNoDecisionAndTransfer(transfer);
		givenRecentTransfers(transfer, 1L);

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.APPROVE);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.PENDING);
		var saved = captureSavedCheck();
		assertThat(saved.getTransferId()).isEqualTo(transfer.getId());
		assertThat(saved.getDecision()).isEqualTo(FraudDecision.APPROVE);
		assertThat(saved.getReason()).isEqualTo("NO_RULES_TRIGGERED");
		assertThat(saved.getVelocityCount()).isEqualTo(1L);
	}

	@Test
	void evaluate_marksTransferUnderReviewWhenAmountIsHigh() {
		var transfer = transfer("150000.00");
		givenNoDecisionAndTransfer(transfer);
		givenRecentTransfers(transfer, 1L);

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.MANUAL_REVIEW);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.FRAUD_CHECK);
		assertThat(captureSavedCheck().getReason()).contains("AMOUNT_ABOVE_REVIEW_LIMIT");
	}

	@Test
	void evaluate_rejectsTransferAboveAmountLimit() {
		var transfer = transfer("2000000.00");
		givenNoDecisionAndTransfer(transfer);
		givenRecentTransfers(transfer, 1L);

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.REJECT);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.REJECTED);
		assertThat(transfer.getStatusReason()).contains("AMOUNT_ABOVE_REJECT_LIMIT");
	}

	@Test
	void evaluate_countsTransfersInWindowRelativeToTransferCreation() {
		var transfer = transfer("10.00");
		givenNoDecisionAndTransfer(transfer);
		givenRecentTransfers(transfer, 6L);

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.MANUAL_REVIEW);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.FRAUD_CHECK);
		verify(transferRepository).countInitiatedBetween(transfer.getFromAccountId(),
				CREATED_AT.minus(Duration.ofMinutes(5)), CREATED_AT);
	}

	@Test
	void evaluate_rejectsVelocityAbuse() {
		var transfer = transfer("10.00");
		givenNoDecisionAndTransfer(transfer);
		givenRecentTransfers(transfer, 11L);

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.REJECT);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.REJECTED);
		assertThat(captureSavedCheck().getVelocityCount()).isEqualTo(11L);
	}

	@Test
	void evaluate_returnsStoredDecisionWithoutRecalculating() {
		var transfer = transfer("100.00");
		var existing = FraudCheck.record(transfer.getId(), FraudDecision.REJECT, "AMOUNT_ABOVE_REJECT_LIMIT", 1L);
		when(fraudCheckRepository.findByTransferId(transfer.getId())).thenReturn(Optional.of(existing));

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).contains(FraudDecision.REJECT);
		verify(fraudCheckRepository, never()).save(any());
		verifyNoInteractions(transferRepository);
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.PENDING);
	}

	@Test
	void evaluate_skipsFinalTransferWithoutDecision() {
		var transfer = transfer("100.00");
		transfer.setStatus(TransferStatus.COMPLETED);
		when(fraudCheckRepository.findByTransferId(transfer.getId())).thenReturn(Optional.empty());
		when(transferRepository.findById(transfer.getId())).thenReturn(Optional.of(transfer));

		var decision = fraudCheckService.evaluate(event(transfer));

		assertThat(decision).isEmpty();
		verify(fraudCheckRepository, never()).save(any());
	}

	@Test
	void evaluate_throwsWhenTransferIsMissing() {
		var transferId = UUID.randomUUID();
		when(fraudCheckRepository.findByTransferId(transferId)).thenReturn(Optional.empty());
		when(transferRepository.findById(transferId)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> fraudCheckService.evaluate(event(transferId)))
				.isInstanceOf(ResourceNotFoundException.class);
	}

	private void givenNoDecisionAndTransfer(Transfer transfer) {
		when(fraudCheckRepository.findByTransferId(transfer.getId())).thenReturn(Optional.empty());
		when(transferRepository.findById(transfer.getId())).thenReturn(Optional.of(transfer));
	}

	private void givenRecentTransfers(Transfer transfer, long count) {
		when(transferRepository.countInitiatedBetween(transfer.getFromAccountId(),
				CREATED_AT.minus(Duration.ofMinutes(5)), CREATED_AT)).thenReturn(count);
	}

	private FraudCheck captureSavedCheck() {
		var captor = ArgumentCaptor.forClass(FraudCheck.class);
		verify(fraudCheckRepository).save(captor.capture());
		return captor.getValue();
	}

	private static Transfer transfer(String amount) {
		var transfer = Transfer.initiate(UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal(amount), "RUB", null);
		transfer.setId(UUID.randomUUID());
		transfer.setCreatedAt(CREATED_AT);
		return transfer;
	}

	private static TransferInitiatedEvent event(Transfer transfer) {
		return event(transfer.getId(), transfer.getFromAccountId(), transfer.getToAccountId(), transfer.getAmount());
	}

	private static TransferInitiatedEvent event(UUID transferId) {
		return event(transferId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10.00"));
	}

	private static TransferInitiatedEvent event(UUID transferId, UUID from, UUID to, BigDecimal amount) {
		return new TransferInitiatedEvent(transferId, from, to, amount, "RUB", CREATED_AT);
	}
}
