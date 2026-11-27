package com.fintech.payments.transfer.service;

import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.repository.AccountRepository;
import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.InsufficientFundsException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.repository.TransferRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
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
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferExecutionServiceTest {

	private static final UUID SMALL_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final UUID LARGE_ID = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");

	@Mock
	private TransferRepository transferRepository;

	@Mock
	private AccountRepository accountRepository;

	@InjectMocks
	private TransferExecutionService transferExecutionService;

	@Test
	void execute_locksTransferRowThenAccountsAndCompletesTransfer() {
		var transfer = transfer(SMALL_ID, LARGE_ID, "100.00", TransferStatus.PENDING);
		var source = account(SMALL_ID, "1000.00");
		var target = account(LARGE_ID, "0.00");
		givenTransferForUpdate(transfer);
		givenLockedAccounts(source, target);

		transferExecutionService.execute(transfer.getId());

		assertThat(source.getBalance()).isEqualByComparingTo("900.00");
		assertThat(target.getBalance()).isEqualByComparingTo("100.00");
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.COMPLETED);

		// Строка перевода блокируется раньше счетов: повторная доставка события
		// не сможет применить деньги параллельно.
		InOrder inOrder = inOrder(transferRepository, accountRepository);
		inOrder.verify(transferRepository).findByIdForUpdate(transfer.getId());
		inOrder.verify(accountRepository).findByIdForUpdate(SMALL_ID);
		inOrder.verify(accountRepository).findByIdForUpdate(LARGE_ID);
	}

	@Test
	void execute_locksAccountsInUuidOrderRegardlessOfTransferDirection() {
		// Перевод идёт от большего UUID к меньшему: блокировка всё равно начинается с меньшего.
		var transfer = transfer(LARGE_ID, SMALL_ID, "10.00", TransferStatus.PENDING);
		givenTransferForUpdate(transfer);
		givenLockedAccounts(account(LARGE_ID, "100.00"), account(SMALL_ID, "0.00"));

		transferExecutionService.execute(transfer.getId());

		InOrder inOrder = inOrder(accountRepository);
		inOrder.verify(accountRepository).findByIdForUpdate(SMALL_ID);
		inOrder.verify(accountRepository).findByIdForUpdate(LARGE_ID);
	}

	@Test
	void execute_throwsWhenInsufficientFundsAndKeepsBalancesUntouched() {
		var transfer = transfer(SMALL_ID, LARGE_ID, "100.00", TransferStatus.PENDING);
		var source = account(SMALL_ID, "50.00");
		var target = account(LARGE_ID, "0.00");
		givenTransferForUpdate(transfer);
		givenLockedAccounts(source, target);

		assertThatThrownBy(() -> transferExecutionService.execute(transfer.getId()))
				.isInstanceOf(InsufficientFundsException.class)
				.hasMessageContaining("Insufficient funds");

		assertThat(source.getBalance()).isEqualByComparingTo("50.00");
		assertThat(target.getBalance()).isEqualByComparingTo("0.00");
		assertThat(transfer.getStatus()).isEqualTo(TransferStatus.PENDING);
	}

	@Test
	void execute_doesNothingForAlreadyCompletedTransfer() {
		var transfer = transfer(SMALL_ID, LARGE_ID, "100.00", TransferStatus.COMPLETED);
		givenTransferForUpdate(transfer);

		transferExecutionService.execute(transfer.getId());

		verifyNoInteractions(accountRepository);
	}

	@Test
	void execute_throwsForRejectedTransfer() {
		var transfer = transfer(SMALL_ID, LARGE_ID, "100.00", TransferStatus.REJECTED);
		givenTransferForUpdate(transfer);

		assertThatThrownBy(() -> transferExecutionService.execute(transfer.getId()))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("cannot be executed");

		verifyNoInteractions(accountRepository);
	}

	@Test
	void validateAccounts_readsWithoutPessimisticLocks() {
		var source = account(SMALL_ID, "1000.00");
		var target = account(LARGE_ID, "0.00");
		when(accountRepository.findById(SMALL_ID)).thenReturn(Optional.of(source));
		when(accountRepository.findById(LARGE_ID)).thenReturn(Optional.of(target));

		var accounts = transferExecutionService.validateAccounts(SMALL_ID, LARGE_ID);

		assertThat(accounts.source()).isSameAs(source);
		assertThat(accounts.target()).isSameAs(target);
		// При создании перевода деньги не двигаются, блокировки не нужны.
		verify(accountRepository, never()).findByIdForUpdate(any());
	}

	@Test
	void validateAccounts_throwsWhenSameAccount() {
		var id = UUID.randomUUID();

		assertThatThrownBy(() -> transferExecutionService.validateAccounts(id, id))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("must differ");

		verifyNoInteractions(accountRepository);
	}

	@Test
	void validateAccounts_throwsWhenCurrenciesDiffer() {
		when(accountRepository.findById(SMALL_ID)).thenReturn(Optional.of(account(SMALL_ID, "1000.00", "RUB")));
		when(accountRepository.findById(LARGE_ID)).thenReturn(Optional.of(account(LARGE_ID, "0.00", "USD")));

		assertThatThrownBy(() -> transferExecutionService.validateAccounts(SMALL_ID, LARGE_ID))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("Currency mismatch");
	}

	@Test
	void lockAndValidateAccounts_throwsWhenSameAccount() {
		var id = UUID.randomUUID();

		assertThatThrownBy(() -> transferExecutionService.lockAndValidateAccounts(id, id))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("must differ");

		verifyNoInteractions(accountRepository);
	}

	@Test
	void lockAndValidateAccounts_throwsWhenCurrenciesDiffer() {
		var source = account(SMALL_ID, "1000.00", "RUB");
		var target = account(LARGE_ID, "0.00", "USD");
		givenLockedAccounts(source, target);

		assertThatThrownBy(() -> transferExecutionService.lockAndValidateAccounts(SMALL_ID, LARGE_ID))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("Currency mismatch");
	}

	@Test
	void lockAndValidateAccounts_throwsWhenAccountIsMissing() {
		when(accountRepository.findByIdForUpdate(SMALL_ID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> transferExecutionService.lockAndValidateAccounts(SMALL_ID, LARGE_ID))
				.isInstanceOf(ResourceNotFoundException.class);
	}

	@Test
	void apply_throwsWhenTransferIsNotPendingAndKeepsBalancesUntouched() {
		var transfer = transfer(SMALL_ID, LARGE_ID, "100.00", TransferStatus.COMPLETED);
		var source = account(SMALL_ID, "1000.00");
		var target = account(LARGE_ID, "0.00");

		assertThatThrownBy(() -> transferExecutionService.apply(
				transfer, new TransferExecutionService.TransferAccounts(source, target)))
				.isInstanceOf(BusinessRuleException.class)
				.hasMessageContaining("cannot be applied");

		assertThat(source.getBalance()).isEqualByComparingTo("1000.00");
		assertThat(target.getBalance()).isEqualByComparingTo("0.00");
	}

	private void givenTransferForUpdate(Transfer transfer) {
		when(transferRepository.findByIdForUpdate(transfer.getId())).thenReturn(Optional.of(transfer));
	}

	private void givenLockedAccounts(Account first, Account second) {
		when(accountRepository.findByIdForUpdate(first.getId())).thenReturn(Optional.of(first));
		when(accountRepository.findByIdForUpdate(second.getId())).thenReturn(Optional.of(second));
	}

	private static Account account(UUID id, String balance) {
		return account(id, balance, "RUB");
	}

	private static Account account(UUID id, String balance, String currency) {
		var account = Account.open("Owner", currency, new BigDecimal(balance));
		account.setId(id);
		return account;
	}

	private static Transfer transfer(UUID fromAccountId, UUID toAccountId, String amount, TransferStatus status) {
		var transfer = Transfer.initiate(fromAccountId, toAccountId, new BigDecimal(amount), "RUB", null);
		transfer.setId(UUID.randomUUID());
		transfer.setCreatedAt(Instant.now());
		transfer.setStatus(status);
		return transfer;
	}
}
