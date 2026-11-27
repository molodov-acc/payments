package com.fintech.payments.transfer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.domain.AccountStatus;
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
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.mapper.TransferMapper;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferServiceTest {

	private static final String IDEMPOTENCY_KEY = "transfer-key-0001";
	private static final Instant CREATED_AT = Instant.parse("2026-11-28T10:00:00Z");

	@Mock
	private TransferRepository transferRepository;

	@Mock
	private IdempotencyService idempotencyService;

	@Mock
	private TransferExecutionService transferExecutionService;

	@Mock
	private ApplicationEventPublisher eventPublisher;

	private final ObjectMapper objectMapper = JsonMapper.builder()
			.addModule(new JavaTimeModule())
			.build();

	private TransferService transferService;

	@BeforeEach
	void setUp() {
		transferService = new TransferService(
				transferRepository,
				Mappers.getMapper(TransferMapper.class),
				idempotencyService,
				objectMapper,
				transferExecutionService,
				eventPublisher
		);
	}

	@Test
	void create_registersPendingTransferAndPublishesEvent() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		var accounts = new TransferExecutionService.TransferAccounts(source, target);
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
		when(transferExecutionService.validateAccounts(source.getId(), target.getId()))
				.thenReturn(accounts);
		when(transferRepository.save(any(Transfer.class))).thenAnswer(invocation -> {
			var transfer = invocation.getArgument(0, Transfer.class);
			transfer.setId(UUID.randomUUID());
			transfer.setCreatedAt(CREATED_AT);
			return transfer;
		});

		var result = transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), " rent "));

		assertThat(result.replayed()).isFalse();
		assertThat(result.response().status()).isEqualTo(TransferStatus.PENDING);
		assertThat(result.response().currency()).isEqualTo("RUB");
		assertThat(result.response().amount()).isEqualByComparingTo("100.00");
		assertThat(result.response().description()).isEqualTo("rent");
		assertThat(result.response().statusReason()).isNull();

		// Деньги при создании не двигаются: исполнение — забота антифрод-консьюмера.
		verify(transferExecutionService, never()).apply(any(), any());

		var eventCaptor = ArgumentCaptor.forClass(TransferInitiatedEvent.class);
		verify(eventPublisher).publishEvent(eventCaptor.capture());
		assertThat(eventCaptor.getValue().transferId()).isEqualTo(result.response().id());
		assertThat(eventCaptor.getValue().fromAccountId()).isEqualTo(source.getId());
		assertThat(eventCaptor.getValue().toAccountId()).isEqualTo(target.getId());
		assertThat(eventCaptor.getValue().amount()).isEqualByComparingTo("100.00");
		assertThat(eventCaptor.getValue().currency()).isEqualTo("RUB");
		assertThat(eventCaptor.getValue().occurredAt()).isEqualTo(CREATED_AT);

		InOrder inOrder = inOrder(transferExecutionService, transferRepository);
		inOrder.verify(transferExecutionService).validateAccounts(source.getId(), target.getId());
		inOrder.verify(transferRepository).save(any(Transfer.class));
		verify(idempotencyService).storeCompleted(
				eq(IDEMPOTENCY_KEY), anyString(), eq(201), anyString(), any());
	}

	@Test
	void create_replaysStoredResponseForSameKeyAndPayload() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		var storedResponse = new TransferResponse(
				UUID.randomUUID(), source.getId(), target.getId(), new BigDecimal("100.00"),
				"RUB", TransferStatus.PENDING, "rent", null, Instant.parse("2026-11-28T10:00:00Z"));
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
		verify(eventPublisher, never()).publishEvent(any(TransferInitiatedEvent.class));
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
	void create_throwsWhenIdempotencyKeyIsTooShort() {
		assertThatThrownBy(() -> transferService.create("short",
				new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), null)))
				.isInstanceOf(BadRequestException.class);
	}

	@Test
	void create_doesNotSaveTransferWhenAccountsCannotBeValidated() {
		var source = account("RUB", AccountStatus.ACTIVE);
		var target = account("RUB", AccountStatus.ACTIVE);
		when(idempotencyService.findByKey(IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
		when(transferExecutionService.validateAccounts(source.getId(), target.getId()))
				.thenThrow(new BusinessRuleException("Source account is not active"));

		assertThatThrownBy(() -> transferService.create(IDEMPOTENCY_KEY,
				new CreateTransferRequest(source.getId(), target.getId(), new BigDecimal("100"), null)))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("not active");

		verify(transferRepository, never()).save(any());
		verify(eventPublisher, never()).publishEvent(any(TransferInitiatedEvent.class));
	}

	@Test
	void search_mapsQueuePageAndUsesFifoSort() {
		var first = transfer(TransferStatus.FRAUD_CHECK, CREATED_AT);
		var second = transfer(TransferStatus.FRAUD_CHECK, CREATED_AT.plusSeconds(60));
		when(transferRepository.findByStatus(eq(TransferStatus.FRAUD_CHECK), any(Pageable.class)))
				.thenReturn(new PageImpl<>(List.of(first, second), PageRequest.of(0, 20), 2));

		var page = transferService.search(TransferStatus.FRAUD_CHECK, 0, 20);

		assertThat(page.content()).hasSize(2);
		assertThat(page.content().getFirst().id()).isEqualTo(first.getId());
		assertThat(page.page()).isZero();
		assertThat(page.size()).isEqualTo(20);
		assertThat(page.totalElements()).isEqualTo(2);
		assertThat(page.totalPages()).isEqualTo(1);

		var captor = ArgumentCaptor.forClass(Pageable.class);
		verify(transferRepository).findByStatus(eq(TransferStatus.FRAUD_CHECK), captor.capture());
		var sort = captor.getValue().getSort();
		assertThat(sort.getOrderFor("createdAt")).isNotNull();
		assertThat(sort.getOrderFor("createdAt").getDirection()).isEqualTo(Sort.Direction.ASC);
		assertThat(sort.getOrderFor("id")).isNotNull();
	}

	@Test
	void search_withoutStatusUsesFindAll() {
		when(transferRepository.findAll(any(Pageable.class)))
				.thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));

		var page = transferService.search(null, 0, 20);

		assertThat(page.content()).isEmpty();
		assertThat(page.totalElements()).isZero();
		verify(transferRepository, never()).findByStatus(any(), any());
	}

	@Test
	void search_rejectsNegativePageBeforeQueryingDatabase() {
		assertThatThrownBy(() -> transferService.search(TransferStatus.FRAUD_CHECK, -1, 20))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("page");

		verifyNoInteractions(transferRepository);
	}

	@Test
	void search_rejectsPageSizeAboveLimit() {
		assertThatThrownBy(() -> transferService.search(null, 0, 101))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("size");

		verifyNoInteractions(transferRepository);
	}

	@Test
	void search_rejectsZeroPageSize() {
		assertThatThrownBy(() -> transferService.search(null, 0, 0))
				.isInstanceOf(BadRequestException.class)
				.hasMessageContaining("size");

		verifyNoInteractions(transferRepository);
	}

	private static Transfer transfer(TransferStatus status, Instant createdAt) {
		var transfer = Transfer.initiate(UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("150000.00"), "RUB", "rent");
		transfer.setId(UUID.randomUUID());
		transfer.setCreatedAt(createdAt);
		transfer.setStatus(status);
		return transfer;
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
