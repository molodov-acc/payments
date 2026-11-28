package com.fintech.payments.outbox;

import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Transactional Outbox на реальных Postgres и Kafka.
 *
 * Что проверяется, чего не могут проверить юнит-тесты:
 *   - строка outbox пишется в той же транзакции, что и перевод: откат создания
 *     не оставляет «призрачного» события в Kafka (его там не было бы видно иначе);
 *   - публикует именно планировщик: тест не дёргает relay руками и ждёт статуса
 *     PUBLISHED (в профиле it интервал 100 мс), а консьюмер доводит перевод до COMPLETED;
 *   - повторный тик не публикует уже отправленное: решение антифрода ровно одно;
 *   - cleanup удаляет только PUBLISHED-строки, NEW и FAILED остаются.
 */
class OutboxFlowIT extends AbstractIntegrationTest {

	@Test
	void schedulerPublishesStoredEventAndCompletesTransfer() throws Exception {
		var source = createAccount("outbox-source", "1000.00");
		var target = createAccount("outbox-target", "0.00");

		// POST напрямую, без хелпера createTransfer: он сам вызывает relay,
		// а здесь мы хотим, чтобы событие отправил планировщик.
		var transferId = postTransfer(source, target, "100.00");

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);

		assertThat(outboxStatus(transferId)).isEqualTo("PUBLISHED");
		assertThat(outboxPayload(transferId)).contains(transferId.toString());
		assertThat(outboxRows(transferId)).isEqualTo(1);
	}

	@Test
	void rejectedTransferCreationLeavesNoOutboxRow() throws Exception {
		var source = createAccount("outbox-rollback", "100.00");

		// Получателя не существует -> 404 и откат всей транзакции создания перевода.
		mockMvc.perform(post("/api/v1/transfers")
						.header("Idempotency-Key", newIdempotencyKey())
						.contentType(MediaType.APPLICATION_JSON)
						.content(objectMapper.writeValueAsString(new CreateTransferRequest(
								source, UUID.randomUUID(), new BigDecimal("10.00"), null))))
				.andExpect(status().isNotFound());

		assertThat(outboxRows()).isZero();
	}

	@Test
	void secondRelayTickDoesNotRepublishCompletedTransfer() {
		var source = createAccount("outbox-dup-source", "1000.00");
		var target = createAccount("outbox-dup-target", "0.00");
		var transferId = createTransfer(source, target, "100.00", newIdempotencyKey());
		awaitTransferStatus(transferId, TransferStatus.COMPLETED);

		var secondTick = outboxRelayService.relayPending();

		assertThat(secondTick.selected()).isZero();
		assertThat(fraudCheckCount(transferId)).isEqualTo(1);
	}

	@Test
	void cleanupDeletesOnlyPublishedMessages() {
		var aggregateId = UUID.randomUUID();
		insertOutboxRow(aggregateId, "PUBLISHED", "now() - interval '10 days'", "now() - interval '10 days'");
		insertOutboxRow(aggregateId, "FAILED", "now() - interval '1 day'", "null");
		insertOutboxRow(aggregateId, "NEW", "now() + interval '1 day'", "null");

		var deleted = outboxRelayService.deletePublishedBefore(Instant.now().minus(Duration.ofDays(7)));

		assertThat(deleted).isEqualTo(1);
		assertThat(statuses(aggregateId)).containsExactly("FAILED", "NEW");
	}

	private UUID postTransfer(UUID fromAccountId, UUID toAccountId, String amount) throws Exception {
		var result = performCreateTransfer(fromAccountId, toAccountId, amount, newIdempotencyKey())
				.andExpect(status().isCreated())
				.andReturn();
		return read(result, TransferResponse.class).id();
	}

	private String outboxStatus(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT status FROM outbox_messages WHERE aggregate_id = ?", String.class, transferId);
	}

	private String outboxPayload(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT payload FROM outbox_messages WHERE aggregate_id = ?", String.class, transferId);
	}

	private int outboxRows(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT count(*) FROM outbox_messages WHERE aggregate_id = ?", Integer.class, transferId);
	}

	private int outboxRows() {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_messages", Integer.class);
	}

	private List<String> statuses(UUID aggregateId) {
		return jdbcTemplate.queryForList(
				"SELECT status FROM outbox_messages WHERE aggregate_id = ? ORDER BY status",
				String.class, aggregateId);
	}

	private int fraudCheckCount(UUID transferId) {
		return jdbcTemplate.queryForObject(
				"SELECT count(*) FROM fraud_checks WHERE transfer_id = ?", Integer.class, transferId);
	}

	/**
	 * Вставка строки в обход приложения — единственный способ получить FAILED и
	 * «отложенную» NEW-строку детерминированно: релей такие состояния сам не создаёт
	 * по команде. Фрагменты SQL заданы константами теста, пользовательских данных здесь нет.
	 */
	private void insertOutboxRow(UUID aggregateId, String status, String nextAttemptAt, String publishedAt) {
		jdbcTemplate.update("""
						INSERT INTO outbox_messages
							(event_type, topic, message_key, aggregate_id, payload, status,
							 created_at, next_attempt_at, published_at)
						VALUES ('transfer.initiated', 'transfer.initiated', ?, ?, '{}', ?,
							 now() - interval '30 days', %s, %s)
						""".formatted(nextAttemptAt, publishedAt),
				aggregateId.toString(), aggregateId, status);
	}
}
