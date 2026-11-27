package com.fintech.payments.transfer.service;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferStatusServiceTest {

	@Mock
	private TransferRepository transferRepository;

	@InjectMocks
	private TransferStatusService transferStatusService;

	@Test
	void markFailed_setsStatusAndReason() {
		var transfer = transfer(TransferStatus.PENDING);
		when(transferRepository.findByIdForUpdate(transfer.getId())).thenReturn(Optional.of(transfer));

		transferStatusService.markFailed(transfer.getId(), "Insufficient funds on account");

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.FAILED);
		assertThat(transfer.getStatusReason()).isEqualTo("Insufficient funds on account");
	}

	@Test
	void markFailed_doesNotOverwriteFinalStatus() {
		var transfer = transfer(TransferStatus.COMPLETED);
		when(transferRepository.findByIdForUpdate(transfer.getId())).thenReturn(Optional.of(transfer));

		transferStatusService.markFailed(transfer.getId(), "late failure");

		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.COMPLETED);
		assertThat(transfer.getStatusReason()).isNull();
	}

	@Test
	void markFailed_throwsWhenTransferIsMissing() {
		var id = UUID.randomUUID();
		when(transferRepository.findByIdForUpdate(id)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> transferStatusService.markFailed(id, "boom"))
				.isInstanceOf(ResourceNotFoundException.class);
	}

	private static Transfer transfer(TransferStatus status) {
		var transfer = Transfer.initiate(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10.00"), "RUB", null);
		transfer.setId(UUID.randomUUID());
		transfer.setCreatedAt(Instant.now());
		transfer.setStatus(status);
		return transfer;
	}
}
