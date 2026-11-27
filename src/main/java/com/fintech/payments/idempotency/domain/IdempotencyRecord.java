package com.fintech.payments.idempotency.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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

@Entity
@Table(name = "idempotency_keys")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class IdempotencyRecord {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "request_key", nullable = false, length = 64)
	private String requestKey;

	/**
	 * SHA-256 от канонического тела запроса: тот же ключ с другим телом — конфликт.
	 */
	@Column(name = "request_hash", nullable = false, length = 64)
	private String requestHash;

	@Column(name = "response_status")
	private Integer responseStatus;

	@Column(name = "response_body", columnDefinition = "text")
	private String responseBody;

	@Column(name = "transfer_id")
	private UUID transferId;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	public static IdempotencyRecord completed(String requestKey, String requestHash, int responseStatus,
											  String responseBody, UUID transferId) {
		var record = new IdempotencyRecord();
		record.requestKey = requestKey;
		record.requestHash = requestHash;
		record.responseStatus = responseStatus;
		record.responseBody = responseBody;
		record.transferId = transferId;
		return record;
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
		if (!(other instanceof IdempotencyRecord record)) {
			return false;
		}
		return id != null && id.equals(record.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
