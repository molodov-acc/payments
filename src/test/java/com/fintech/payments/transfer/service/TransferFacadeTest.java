package com.fintech.payments.transfer.service;

import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferFacadeTest {

	private static final String IDEMPOTENCY_KEY = "transfer-key-0001";

	@Mock
	private TransferService transferService;

	@Mock
	private PaymentsMetrics paymentsMetrics;

	@InjectMocks
	private TransferFacade transferFacade;

	@Test
	void create_countsNewTransferAsCreated() {
		var request = new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10"), null);
		var created = new TransferCreationResult(response(request, UUID.randomUUID()), false);
		when(transferService.create(anyString(), any(CreateTransferRequest.class))).thenReturn(created);

		var result = transferFacade.create(IDEMPOTENCY_KEY, request);

		assertThat(result).isSameAs(created);
		verify(paymentsMetrics).transferRequested(false);
	}

	@Test
	void create_retriesOnceWhenConcurrentRequestInsertedSameKey() {
		var request = new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10"), null);
		var replay = new TransferCreationResult(
				new TransferResponse(UUID.randomUUID(), request.fromAccountId(), request.toAccountId(),
						new BigDecimal("10.00"), "RUB", com.fintech.payments.transfer.domain.TransferStatus.PENDING,
						null, null, null),
				true);
		var race = new DataIntegrityViolationException("insert failed",
				new RuntimeException("duplicate key value violates unique constraint \"uq_idempotency_keys_request_key\""));
		when(transferService.create(anyString(), any(CreateTransferRequest.class)))
				.thenThrow(race)
				.thenReturn(replay);

		var result = transferFacade.create(IDEMPOTENCY_KEY, request);

		assertThat(result.replayed()).isTrue();
		verify(transferService, times(2)).create(anyString(), any(CreateTransferRequest.class));
		// Ветка гонки заканчивается replay-ответом — метрика должна это отразить.
		verify(paymentsMetrics).transferRequested(true);
	}

	@Test
	void create_rethrowsIntegrityViolationThatIsNotIdempotencyRace() {
		var request = new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10"), null);
		var violation = new DataIntegrityViolationException("check constraint violated");
		when(transferService.create(anyString(), any(CreateTransferRequest.class))).thenThrow(violation);

		assertThatThrownBy(() -> transferFacade.create(IDEMPOTENCY_KEY, request))
				.isSameAs(violation);

		verify(transferService, times(1)).create(anyString(), any(CreateTransferRequest.class));
		// Неуспешный запрос не считается созданным переводом.
		verifyNoInteractions(paymentsMetrics);
	}

	@Test
	void getById_delegatesToTransactionalService() {
		var id = UUID.randomUUID();
		when(transferService.getById(id)).thenReturn(
				new TransferResponse(id, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10.00"),
						"RUB", com.fintech.payments.transfer.domain.TransferStatus.PENDING, null, null, null));

		assertThat(transferFacade.getById(id).id()).isEqualTo(id);
	}

	private static TransferResponse response(CreateTransferRequest request, UUID id) {
		return new TransferResponse(id, request.fromAccountId(), request.toAccountId(),
				new BigDecimal("10.00"), "RUB", com.fintech.payments.transfer.domain.TransferStatus.PENDING,
				null, null, null);
	}
}
