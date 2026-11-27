package com.fintech.payments.fraud.repository;

import com.fintech.payments.fraud.domain.FraudCheck;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface FraudCheckRepository extends JpaRepository<FraudCheck, UUID> {

	/**
	 * transfer_id уникален в БД, поэтому Optional, а не List.
	 * Используется для проверки "этот перевод уже проверяли?".
	 */
	Optional<FraudCheck> findByTransferId(UUID transferId);
}
