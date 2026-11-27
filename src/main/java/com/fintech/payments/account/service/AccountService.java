package com.fintech.payments.account.service;

import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.dto.AccountResponse;
import com.fintech.payments.account.dto.CreateAccountRequest;
import com.fintech.payments.account.mapper.AccountMapper;
import com.fintech.payments.account.repository.AccountRepository;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountService {

	private static final String DEFAULT_CURRENCY = "RUB";

	private final AccountRepository accountRepository;
	private final AccountMapper accountMapper;

	@Transactional
	public AccountResponse create(CreateAccountRequest request) {
		var account = Account.open(
				request.ownerName().trim(),
				resolveCurrency(request.currency()),
				resolveInitialBalance(request.initialBalance())
		);
		return accountMapper.toResponse(accountRepository.save(account));
	}

	public AccountResponse getById(UUID id) {
		return accountRepository.findById(id)
				.map(accountMapper::toResponse)
				.orElseThrow(() -> new ResourceNotFoundException("Account %s not found".formatted(id)));
	}

	private static String resolveCurrency(String currency) {
		return currency == null ? DEFAULT_CURRENCY : currency.toUpperCase(Locale.ROOT);
	}

	private static BigDecimal resolveInitialBalance(BigDecimal initialBalance) {
		return initialBalance == null
				? BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY)
				: initialBalance.setScale(2, RoundingMode.UNNECESSARY);
	}
}
