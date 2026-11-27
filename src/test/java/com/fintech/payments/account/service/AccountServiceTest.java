package com.fintech.payments.account.service;

import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.domain.AccountStatus;
import com.fintech.payments.account.dto.AccountResponse;
import com.fintech.payments.account.dto.CreateAccountRequest;
import com.fintech.payments.account.mapper.AccountMapper;
import com.fintech.payments.account.repository.AccountRepository;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AccountServiceTest {

	@Mock
	private AccountRepository accountRepository;

	@Mock
	private AccountMapper accountMapper;

	@InjectMocks
	private AccountService accountService;

	@Test
	void create_appliesDefaultsWhenOptionalFieldsAreMissing() {
		when(accountRepository.save(any(Account.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		when(accountMapper.toResponse(any(Account.class)))
				.thenAnswer(invocation -> toResponse(invocation.getArgument(0)));

		accountService.create(new CreateAccountRequest("  Ivan Petrov  ", null, null));

		var captor = ArgumentCaptor.forClass(Account.class);
		verify(accountRepository).save(captor.capture());
		var saved = captor.getValue();

		assertThat(saved.getOwnerName()).isEqualTo("Ivan Petrov");
		assertThat(saved.getCurrency()).isEqualTo("RUB");
		assertThat(saved.getBalance()).isEqualByComparingTo("0.00");
		assertThat(saved.getStatus()).isEqualTo(AccountStatus.ACTIVE);
	}

	@Test
	void create_normalizesCurrencyAndScalesBalance() {
		when(accountRepository.save(any(Account.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		when(accountMapper.toResponse(any(Account.class)))
				.thenAnswer(invocation -> toResponse(invocation.getArgument(0)));

		accountService.create(new CreateAccountRequest("Ivan Petrov", "usd", new BigDecimal("100")));

		var captor = ArgumentCaptor.forClass(Account.class);
		verify(accountRepository).save(captor.capture());

		assertThat(captor.getValue().getCurrency()).isEqualTo("USD");
		assertThat(captor.getValue().getBalance()).isEqualByComparingTo("100.00");
	}

	@Test
	void getById_throwsWhenAccountDoesNotExist() {
		var id = UUID.randomUUID();
		when(accountRepository.findById(id)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> accountService.getById(id))
				.isInstanceOf(ResourceNotFoundException.class)
				.hasMessageContaining(id.toString());
	}

	private static AccountResponse toResponse(Account account) {
		return new AccountResponse(
				account.getId(),
				account.getOwnerName(),
				account.getCurrency(),
				account.getBalance(),
				account.getStatus(),
				account.getCreatedAt(),
				account.getUpdatedAt()
		);
	}
}
