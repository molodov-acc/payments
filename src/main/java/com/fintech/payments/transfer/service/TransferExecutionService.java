package com.fintech.payments.transfer.service;

import com.fintech.payments.account.domain.Account;
import com.fintech.payments.account.domain.AccountStatus;
import com.fintech.payments.account.repository.AccountRepository;
import com.fintech.payments.common.exception.BusinessRuleException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Исполнение перевода: списание и зачисление денег.
 * Вызывается только после решения антифрода APPROVE.
 * Обязательно выполняется в транзакции и только с пессимистичными блокировками.
 */
@Service
@RequiredArgsConstructor
public class TransferExecutionService {

	private final TransferRepository transferRepository;
	private final AccountRepository accountRepository;

	/**
	 * Пара счетов перевода. source/target восстановлены по направлению перевода,
	 * хотя сами блокировки брались в детерминированном порядке ID.
	 */
	public record TransferAccounts(Account source, Account target) {
	}

	/**
	 * Проверки без блокировок — для создания перевода, когда деньги ещё не двигаются.
	 * Между созданием и исполнением счёт может измениться, поэтому исполнение
	 * повторно валидирует пару уже под PESSIMISTIC_WRITE (lockAndValidateAccounts).
	 */
	public TransferAccounts validateAccounts(UUID fromAccountId, UUID toAccountId) {
		if (fromAccountId.equals(toAccountId)) {
			throw new BusinessRuleException("Source and destination accounts must differ");
		}
		var source = accountRepository.findById(fromAccountId)
				.orElseThrow(() -> new ResourceNotFoundException("Account %s not found".formatted(fromAccountId)));
		var target = accountRepository.findById(toAccountId)
				.orElseThrow(() -> new ResourceNotFoundException("Account %s not found".formatted(toAccountId)));
		validatePair(source, target);
		return new TransferAccounts(source, target);
	}

	/**
	 * Блокирует оба счёта и валидирует их для перевода.
	 * Порядок блокировки одинаков для встречных переводов (A->B и B->A), поэтому
	 * транзакции выстраиваются в очередь и не провоцируют deadlock.
	 */
	@Transactional
	public TransferAccounts lockAndValidateAccounts(UUID fromAccountId, UUID toAccountId) {
		if (fromAccountId.equals(toAccountId)) {
			throw new BusinessRuleException("Source and destination accounts must differ");
		}

		// Счета блокируются строго в одном порядке: встречные переводы
		// A->B и B->A встанут в очередь на одном и том же счёте, deadlock невозможен.
		// Сортируем по строковому hex-представлению (беззнаковый порядок), а не через
		// UUID.compareTo: он сравнивает знаковые long, и "ffffffff-..." оказался бы
		// раньше "00000000-...", разойдясь с ORDER BY uuid в PostgreSQL.
		var orderedIds = Stream.of(fromAccountId, toAccountId)
				.sorted(Comparator.comparing(UUID::toString))
				.toList();

		var first = lockAccount(orderedIds.get(0));
		var second = lockAccount(orderedIds.get(1));

		var source = fromAccountId.equals(first.getId()) ? first : second;
		var target = source == first ? second : first;

		validatePair(source, target);
		return new TransferAccounts(source, target);
	}

	/**
	 * Двигает деньги по уже заблокированным счетам и завершает перевод.
	 */
	@Transactional
	public void apply(Transfer transfer, TransferAccounts accounts) {
		if (transfer.getStatus() != TransferStatus.PENDING) {
			throw new BusinessRuleException(
					"Transfer %s cannot be applied in status %s".formatted(transfer.getId(), transfer.getStatus()));
		}
		var source = accounts.source();
		var target = accounts.target();
		if (!source.getCurrency().equals(transfer.getCurrency())
				|| !target.getCurrency().equals(transfer.getCurrency())) {
			throw new BusinessRuleException("Currency mismatch between transfer and accounts");
		}

		source.withdraw(transfer.getAmount());
		target.deposit(transfer.getAmount());
		transfer.complete();
	}

	/**
	 * Идемпотентное исполнение перевода по id — вызывается антифрод-консьюмером после APPROVE.
	 * Повторный вызов для уже COMPLETED перевода — no-op.
	 *
	 * Строка перевода блокируется первой: повторная доставка события или два консьюмера
	 * после rebalance не смогут применить один перевод дважды. Повторная попытка после
	 * неудачи (Kafka retry) увидит актуальный статус, а не устаревшую копию из кэша.
	 */
	@Transactional
	public void execute(UUID transferId) {
		var transfer = transferRepository.findByIdForUpdate(transferId)
				.orElseThrow(() -> new ResourceNotFoundException("Transfer %s not found".formatted(transferId)));

		if (transfer.getStatus() == TransferStatus.COMPLETED) {
			return;
		}
		if (transfer.getStatus() != TransferStatus.PENDING) {
			throw new BusinessRuleException(
					"Transfer %s cannot be executed in status %s".formatted(transferId, transfer.getStatus()));
		}

		var accounts = lockAndValidateAccounts(transfer.getFromAccountId(), transfer.getToAccountId());
		apply(transfer, accounts);
	}

	private Account lockAccount(UUID id) {
		return accountRepository.findByIdForUpdate(id)
				.orElseThrow(() -> new ResourceNotFoundException("Account %s not found".formatted(id)));
	}

	private static void validatePair(Account source, Account target) {
		if (source.getStatus() != AccountStatus.ACTIVE) {
			throw new BusinessRuleException("Source account %s is not active".formatted(source.getId()));
		}
		if (target.getStatus() != AccountStatus.ACTIVE) {
			throw new BusinessRuleException("Destination account %s is not active".formatted(target.getId()));
		}
		if (!source.getCurrency().equals(target.getCurrency())) {
			throw new BusinessRuleException("Currency mismatch: %s and %s"
					.formatted(source.getCurrency(), target.getCurrency()));
		}
	}
}
