package com.fintech.payments.account.repository;

import com.fintech.payments.account.domain.Account;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface AccountRepository extends JpaRepository<Account, UUID> {

	/**
	 * SELECT ... FOR UPDATE. Блокировка строки на время транзакции:
	 * параллельный перевод не сможет прочитать/изменить этот счёт, пока не завершится текущий.
	 * Используется только внутри @Transactional.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select a from Account a where a.id = :id")
	Optional<Account> findByIdForUpdate(@Param("id") UUID id);
}
