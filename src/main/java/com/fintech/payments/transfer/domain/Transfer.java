package com.fintech.payments.transfer.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Перевод. Ссылки на счета хранятся как UUID, а не @ManyToOne:
 * не тянем ленивые связи (N+1), счета читаются отдельно с нужными блокировками.
 */
@Entity
@Table(name = "transfers")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Transfer {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "from_account_id", nullable = false)
	private UUID fromAccountId;

	@Column(name = "to_account_id", nullable = false)
	private UUID toAccountId;

	@Column(name = "amount", nullable = false, precision = 19, scale = 2)
	private BigDecimal amount;

	@Column(name = "currency", nullable = false, length = 3)
	private String currency;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 30)
	private TransferStatus status;

	@Column(name = "description", length = 255)
	private String description;

	/**
	 * Причина текущего статуса: текст ошибки исполнения для FAILED
	 * или сработавшее правило антифрода для REJECTED. Для остальных статусов null.
	 */
	@Column(name = "status_reason", length = 500)
	private String statusReason;

	@Version
	@Column(name = "version", nullable = false)
	private long version;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	public static Transfer initiate(UUID fromAccountId, UUID toAccountId, BigDecimal amount,
									String currency, String description) {
		var transfer = new Transfer();
		transfer.fromAccountId = fromAccountId;
		transfer.toAccountId = toAccountId;
		transfer.amount = amount;
		transfer.currency = currency;
		transfer.description = description;
		transfer.status = TransferStatus.PENDING;
		return transfer;
	}

	public void complete() {
		this.status = TransferStatus.COMPLETED;
	}

	/**
	 * MANUAL_REVIEW: автоматических правил недостаточно, деньги не двигались.
	 */
	public void markUnderReview() {
		this.status = TransferStatus.FRAUD_CHECK;
	}

	/**
	 * APPROVE в ручном разборе: человек одобрил перевод, деньги ещё не двигались.
	 * Переводим в PENDING — из этого же статуса стартует автоматически одобренный
	 * перевод, поэтому контракт execute() менять не нужно.
	 */
	public void approveManually() {
		this.status = TransferStatus.PENDING;
		this.statusReason = null;
	}

	/**
	 * REJECT: антифрод отклонил перевод, деньги не двигались.
	 */
	public void reject(String reason) {
		this.status = TransferStatus.REJECTED;
		this.statusReason = truncate(reason);
	}

	/**
	 * FAILED: исполнение одобренного перевода не удалось
	 * (например, на счёте уже нет денег).
	 */
	public void markFailed(String reason) {
		this.status = TransferStatus.FAILED;
		this.statusReason = truncate(reason);
	}

	@PrePersist
	void onCreate() {
		var now = Instant.now();
		createdAt = now;
		updatedAt = now;
		if (status == null) {
			status = TransferStatus.PENDING;
		}
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}

	/**
	 * Причина пишется в varchar(500). Обрезаем заранее, чтобы длинное сообщение
	 * об ошибке не уронило UPDATE на уровне БД.
	 */
	private static String truncate(String reason) {
		if (reason == null || reason.length() <= 500) {
			return reason;
		}
		return reason.substring(0, 500);
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof Transfer transfer)) {
			return false;
		}
		return id != null && id.equals(transfer.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
