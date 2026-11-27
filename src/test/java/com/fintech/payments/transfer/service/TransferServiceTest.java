package com.fintech.payments.transfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.domain.AccountStatus;
import com.fintech.payments.account.repository.AccountRepository;
import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.idempotency.domain.IdempotencyRecord;
import com.fintech.payments.idempotency.service.IdempotencyService;
import com.fintech.payments.idempotency.service.RequestHasher;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.mapper.TransferMapper;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferServiceTest {

	private static final String IDEMPOTENCY_KEY = "transfer-key-0001";

	@Mock
	private TransferRepository transferRepository;

	@Mock
	private AccountRepository accountRepository;

	@Mock
	private IdempotencyService idempotencyService;

	private final ObjectMapper objectMapper = JsonMapper.builder()
			.addModule(new JavaTimeModule())
			.build();

	private TransferService transferService;

	@BeforeEach
	void setUp() {
		transferService = new TransferService(
				transferRepository,
				accountRepository,
				Mappers.getMapper(TransferMapper.class),
				idempotencyService,
				objectMapper
		);
	}

	@Test
	void create_storesPendingTransferAndIdempotencyRecord() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		givenAccounts(source, target);
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
		when(transferRepository.save(any(Transfer.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));

		var result = transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), " rent "));

		assertThat(result.replayed()).isFalse();
		assertThat(result.response().status()).isEqualTo(TransferStatus.PENDING);
		assertThat(result.response().currency()).isEqualTo("RUB");
		assertThat(result.response().amount()).isEqualByComparingTo("100.00");
		assertThat(result.response().description()).isEqualTo("rent");

		var captor = ArgumentCaptor.forClass(Transfer.class);
		verify(transferRepository).save(captor.capture());
		assertThat(captor.getValue().getStatus()).isEqualTo(TransferStatus.PENDING);
		verify(idempotencyService).storeCompleted(
				eq(IDEMPOTENCY_KEY), anyString(), eq(201), anyString(), any());
	}

	@Test
	void create_replaysStoredResponseForSameKeyAndPayload() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		var storedResponse = new TransferResponse(
				UUID.randomUUID(), source.getId(), target.getId(), new BigDecimal("100.00"),
				"RUB", TransferStatus.PENDING, "rent", Instant.parse("2026-11-28T10:00:00Z"));
		var hash = RequestHasher.sha256("%s|%s|%s|%s".formatted(
				source.getId(), target.getId(), "100.00", "rent"));
		var record = IdempotencyRecord.completed(
				IDEMPOTENCY_KEY, hash, 201, writeJson(storedResponse), storedResponse.id());
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.of(record));

		var result = transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), "rent"));

		assertThat(result.replayed()).isTrue();
		assertThat(result.response().id()).isEqualTo(storedResponse.id());
		verify(transferRepository, never()).save(any());
	}

	@Test
	void create_throwsConflictWhenSameKeyUsedWithDifferentPayload() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		var record = IdempotencyRecord.completed(
				IDEMPOTENCY_KEY, RequestHasher.sha256("other-payload"), 201, "{}", UUID.randomUUID());
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.of(record));

		assertThatThrownBy(() -> transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), "rent")))
				.isInstanceOf(ConflictException.class)
				.hasMessageContaining(IDEMPOTENCY_KEY);
	}

	@Test
	void create_throwsWhenSourceAndTargetAreTheSameAccount() {
		var source = account("RUB", AccountStatus.ACTIVE);
		when(accountRepository.findById(source.getId())).thenReturn(Optional.of(source));
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), source.getId(), new BigDecimal("100"), null)))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("must differ");
	}

	@Test
	void create_throwsWhenCurrenciesDiffer() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("USD", AccountStatus.ACTIVE);
		givenAccounts(source, target);
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), null)))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("Currency mismatch");
	}

	@Test
	void create_throwsWhenIdempotencyKeyIsTooShort() {
		assertThatThrownBy(() -> transferService.create("short",
				new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), null)))
				.isInstanceOf(BadRequestException.class);
	}

	private void givenAccounts(Account source, Account target) {
		when(accountRepository.findById(source.getId())).thenReturn(Optional.of(source));
		when(accountRepository.findById(target.getId())).thenReturn(Optional.of(target));
	}

	private static Account account(String currency, AccountStatus status) {
		var account = Account.open("Owner", currency, new BigDecimal("1000.00"));
		account.setId(UUID.randomUUID());
		account.setStatus(status);
		return account;
	}

	private String writeJson(TransferResponse response) {
		try {
			return objectMapper.writeValueAsString(response);
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}
}
