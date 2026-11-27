package com.fintech.payments.transfer.repository;

import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface TransferRepository extends JpaRepository<Transfer, UUID> {

	/**
	 * Блокировка строки перевода на время исполнения: две доставки одного события
	 * (rebalance, ручной replay) не применят деньги дважды. Захватывается до блокировки
	 * счетов — порядок одинаков для всех исполнений, deadlock исключён.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select t from Transfer t where t.id = :id")
	Optional<Transfer> findByIdForUpdate(@Param("id") UUID id);

	/**
	 * Velocity-правило: сколько переводов счёт инициировал в окне [from, to].
	 * Окно считается от createdAt самого перевода, поэтому решение воспроизводимо
	 * и не зависит от задержки доставки события из Kafka.
	 * Покрывается индексом idx_transfers_from_account_created.
	 */
	@Query("""
			select count(t) from Transfer t
			where t.fromAccountId = :fromAccountId
			  and t.createdAt between :from and :to
			""")
	long countInitiatedBetween(@Param("fromAccountId") UUID fromAccountId,
							   @Param("from") Instant from,
							   @Param("to") Instant to);

	/**
	 * Очередь разбора: переводы в заданном статусе. Сортировку и размер
	 * страницы задаёт сервис (FIFO по createdAt), запрос покрывает
	 * индекс idx_transfers_status_created.
	 */
	Page<Transfer> findByStatus(TransferStatus status, Pageable pageable);
}

