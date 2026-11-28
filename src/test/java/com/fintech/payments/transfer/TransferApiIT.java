package com.fintech.payments.transfer;

import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозной REST-путь на реальной инфраструктуре:
 * HTTP -> Postgres -> Kafka -> антифрод -> Postgres.
 *
 * Юнит-тесты такую связку не проверяют: там моки, а здесь настоящие миграции
 * Liquibase, ddl-auto: validate на живом DDL, outbox-relay вместо прямой публикации
 * и работающий @KafkaListener.
 */
class TransferApiIT extends AbstractIntegrationTest {

	@Test
	void approvedTransferIsCompletedAndMovesMoney() {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "500.00");

		var transferId = createTransfer(from, to, "250.00", newIdempotencyKey());

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(readBalance(from)).isEqualByComparingTo("750.00");
		assertThat(readBalance(to)).isEqualByComparingTo("750.00");
		assertThat(transferIds()).containsExactly(transferId);
	}

	@Test
	void repeatedRequestReturnsStoredResponseAndMovesMoneyOnce() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var key = newIdempotencyKey();

		var first = read(performCreateTransfer(from, to, "100.00", key)
				.andExpect(status().isCreated())
				.andReturn(), TransferResponse.class);
		var second = read(performCreateTransfer(from, to, "100.00", key)
				.andExpect(status().isOk())
				.andReturn(), TransferResponse.class);

		awaitTransferStatus(first.id(), TransferStatus.COMPLETED);
		assertThat(second.id()).isEqualTo(first.id());
		assertThat(readBalance(from)).isEqualByComparingTo("900.00");
		assertThat(readBalance(to)).isEqualByComparingTo("100.00");
		assertThat(transferIds()).containsExactly(first.id());
	}

	@Test
	void sameKeyWithDifferentPayloadIsConflict() throws Exception {
		var from = createAccount("Alice", "1000.00");
		var to = createAccount("Bob", "0.00");
		var key = newIdempotencyKey();

		var transferId = createTransfer(from, to, "100.00", key);

		performCreateTransfer(from, to, "200.00", key)
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.type").value("https://api.payments.local/errors/conflict"));

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(transferIds()).containsExactly(transferId);
	}

	@Test
	void liquibaseChangeSetsAreAppliedToEmptyDatabase() {
		var applied = jdbcTemplate.queryForList("SELECT id FROM databasechangelog", String.class);

		assertThat(applied).contains(
				"000-baseline",
				"001-create-accounts",
				"002-create-transfers",
				"003-create-fraud-checks",
				"004-create-transfer-reviews");
	}

	private List<UUID> transferIds() {
		return jdbcTemplate.queryForList("SELECT id FROM transfers", UUID.class);
	}
}
