package com.fintech.payments.transfer.domain;

public enum TransferStatus {
	PENDING,
	FRAUD_CHECK,
	COMPLETED,
	REJECTED,
	FAILED
}
