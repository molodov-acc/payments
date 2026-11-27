package com.fintech.payments.account.domain;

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

@Entity
@Table(name = "accounts")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Account {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(name = "owner_name", nullable = false, length = 200)
	private String ownerName;

	@Column(name = "currency", nullable = false, length = 3)
	private String currency;

	@Column(name = "balance", nullable = false, precision = 19, scale = 2)
	private BigDecimal balance;

	@Enumerated(EnumType.STRING)
	@Column(name = "status", nullable = false, length = 20)
	private AccountStatus status;

	/**
	 * Optimistic lock. Дополнительная (дешёвая) защита от lost update.
	 * Для денежных переводов используется вместе с PESSIMISTIC_WRITE, а не вместо него.
	 */
	@Version
	@Column(name = "version", nullable = false)
	private long version;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	public static Account open(String ownerName, String currency, BigDecimal initialBalance) {
		var account = new Account();
		account.ownerName = ownerName;
		account.currency = currency;
		account.balance = initialBalance;
		account.status = AccountStatus.ACTIVE;
		return account;
	}

	@PrePersist
	void onCreate() {
		var now = Instant.now();
		createdAt = now;
		updatedAt = now;
		if (status == null) {
			status = AccountStatus.ACTIVE;
		}
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}

	// equals/hashCode только по id и только для уже сохранённой сущности.
	// hashCode константный: id появляется после persist, хеш не должен меняться в Set/Map.
	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		if (!(other instanceof Account account)) {
			return false;
		}
		return id != null && id.equals(account.id);
	}

	@Override
	public int hashCode() {
		return getClass().hashCode();
	}
}
