package com.fintech.payments.fraud.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * Аудит антифрод-проверки перевода. Одна строка на перевод
 * (UNIQUE(transfer_id) в БД) — это же и защита от повторной обработки события.
 */
@Entity
@Table(name = "fraud_checks")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class FraudCheck {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "transfer_id", nullable = false)
	private UUID transferId;

	@Enumerated(EnumType.STRING)
	@Column(name = "decision", nullable = false, length = 20)
	private FraudDecision decision;

	/**
	 * Код сработавшего правила и наблюдаемые значения:
	 * "AMOUNT_ABOVE_REJECT_LIMIT: amount=2000000.00, limit=1000000.00".
	 */
	@Column(name = "reason", nullable = false, length = 500)
	private String reason;

	@Column(name = "velocity_count", nullable = false)
	private long velocityCount;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	public static FraudCheck record(UUID transferId, FraudDecision decision, String reason, long velocityCount) {
		var check = new FraudCheck();
		check.transferId = transferId;
		check.decision = decision;
		check.reason = reason;
		check.velocityCount = velocityCount;
		return check;
	}

	@PrePersist
	void onCreate() {
		createdAt = Instant.now();
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof FraudCheck fraudCheck)) {
			return false;
		}
		return id != null && id.equals(fraudCheck.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
