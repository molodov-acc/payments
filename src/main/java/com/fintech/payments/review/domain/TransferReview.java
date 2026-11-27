package com.fintech.payments.review.domain;

import com.fintech.payments.transfer.domain.TransferStatus;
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

import java.time.Instant;
import java.util.UUID;

/**
 * Append-only аудит ручного разбора: кто, когда, что решил и почему.
 * Сеттеров нет намеренно — строка пишется один раз. UNIQUE(transfer_id)
 * в БД означает "один перевод — одно ручное решение".
 */
@Entity
@Table(name = "transfer_reviews")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TransferReview {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "transfer_id", nullable = false, updatable = false)
	private UUID transferId;

	@Enumerated(EnumType.STRING)
	@Column(name = "action", nullable = false, updatable = false, length = 20)
	private ReviewAction action;

	/**
	 * Кто принял решение. Пока это значение заголовка X-Reviewer-Id:
	 * заявленная, а не проверенная личность (см. ADR шага 9).
	 * При переходе на Spring Security сюда попадёт subject из токена.
	 */
	@Column(name = "reviewer", nullable = false, updatable = false, length = 100)
	private String reviewer;

	/**
	 * Обоснование решения. Для REJECT обязательно (проверяется в фасаде),
	 * для APPROVE — опционально.
	 */
	@Column(name = "comment", updatable = false, length = 500)
	private String comment;

	/**
	 * Статус, из которого перевод забрал ревьюер. Сейчас всегда FRAUD_CHECK,
	 * но храним явно: аудит должен читаться без реконструкции истории.
	 */
	@Enumerated(EnumType.STRING)
	@Column(name = "previous_status", nullable = false, updatable = false, length = 30)
	private TransferStatus previousStatus;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	public static TransferReview record(UUID transferId, ReviewAction action, String reviewer,
										String comment, TransferStatus previousStatus) {
		var review = new TransferReview();
		review.transferId = transferId;
		review.action = action;
		review.reviewer = reviewer;
		review.comment = comment;
		review.previousStatus = previousStatus;
		return review;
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
		if (!(other instanceof TransferReview review)) {
			return false;
		}
		return id != null && id.equals(review.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
