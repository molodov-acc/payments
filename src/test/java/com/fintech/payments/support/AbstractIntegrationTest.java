package com.fintech.payments.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.account.dto.AccountResponse;
import com.fintech.payments.account.dto.CreateAccountRequest;
import com.fintech.payments.outbox.relay.OutboxRelayService;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * База интеграционных тестов: полный Spring-контекст, реальный Postgres,
 * реальный Kafka, HTTP через MockMvc (без открытия порта).
 *
 * Что здесь проверяется по построению:
 *   - Liquibase-миграции применяются на пустую БД;
 *   - ddl-auto: validate сравнивает Entity с реальным DDL (иначе контекст не поднимется);
 *   - @KafkaListener, NewTopic и outbox-relay (публикация событий из БД) работают вместе.
 *
 * Тесты делят одну БД и один брокер, поэтому состояние чистится перед каждым тестом.
 * @Transactional на тесте здесь не работает как изоляция: консьюмер пишет в БД
 * в другом потоке и другой транзакцией, его коммит откатить нельзя.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("it")
@Import(TestcontainersConfiguration.class)
public abstract class AbstractIntegrationTest {

	protected static final Duration ASYNC_TIMEOUT = Duration.ofSeconds(30);
	protected static final Duration POLL_INTERVAL = Duration.ofMillis(100);

	/**
	 * Поля с @Autowired — только в тестах: правило «constructor injection»
	 * относится к продакшн-коду, а тест-класс создаёт JUnit, не Spring.
	 */
	@Autowired
	protected MockMvc mockMvc;

	@Autowired
	protected ObjectMapper objectMapper;

	@Autowired
	protected JdbcTemplate jdbcTemplate;

	/**
	 * Релей outbox. В проде тик делает планировщик; в тестах мы вызываем его явно
	 * сразу после создания перевода — так сценарии не зависят от расписания,
	 * не платят до 100 мс за перевод и не оставляют «хвостовых» NEW-строк,
	 * которые могли бы уехать в Kafka уже после TRUNCATE следующего теста.
	 */
	@Autowired
	protected OutboxRelayService outboxRelayService;

	/**
	 * Порядок таблиц не важен из-за CASCADE, но перечислены все: так список
	 * приходится обновлять при появлении новой таблицы, и это заметно на ревью.
	 */
	@BeforeEach
	protected void resetDatabase() {
		jdbcTemplate.execute("""
				TRUNCATE TABLE outbox_messages, transfer_reviews, fraud_checks, idempotency_keys, transfers, accounts
				RESTART IDENTITY CASCADE
				""");
	}

	protected UUID createAccount(String ownerName, String initialBalance) {
		return createAccount(ownerName, initialBalance, "RUB");
	}

	protected UUID createAccount(String ownerName, String initialBalance, String currency) {
		var request = new CreateAccountRequest(ownerName, currency, new BigDecimal(initialBalance));
		try {
			var result = mockMvc.perform(post("/api/v1/accounts")
							.contentType(MediaType.APPLICATION_JSON)
							.content(objectMapper.writeValueAsString(request)))
					.andExpect(status().isCreated())
					.andReturn();
			return read(result, AccountResponse.class).id();
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot create account via REST", ex);
		}
	}

	protected UUID createTransfer(UUID fromAccountId, UUID toAccountId, String amount, String idempotencyKey) {
		try {
			var result = performCreateTransfer(fromAccountId, toAccountId, amount, idempotencyKey)
					.andExpect(status().isCreated())
					.andReturn();
			// Явный тик relay: событие из outbox уходит в брокер детерминированно,
			// в тестовом потоке, а не «когда-нибудь по расписанию».
			outboxRelayService.relayPending();
			return read(result, TransferResponse.class).id();
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot create transfer via REST", ex);
		}
	}

	protected ResultActions performCreateTransfer(UUID fromAccountId, UUID toAccountId,
			String amount, String idempotencyKey) {
		var request = new CreateTransferRequest(fromAccountId, toAccountId, new BigDecimal(amount), "it transfer");
		try {
			return mockMvc.perform(post("/api/v1/transfers")
					.header("Idempotency-Key", idempotencyKey)
					.contentType(MediaType.APPLICATION_JSON)
					.content(objectMapper.writeValueAsString(request)));
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot call POST /api/v1/transfers", ex);
		}
	}

	/**
	 * Статус меняется асинхронно: событие публикует outbox-relay, решение принимает
	 * консьюмер в другом потоке. Поэтому не Thread.sleep, а Awaitility:
	 * опрос до 30 секунд с ранним выходом, как только состояние совпало.
	 */
	protected void awaitTransferStatus(UUID transferId, TransferStatus expected) {
		await().atMost(ASYNC_TIMEOUT)
				.pollInterval(POLL_INTERVAL)
				.untilAsserted(() -> assertThat(readTransferStatus(transferId)).isEqualTo(expected));
	}

	protected TransferStatus readTransferStatus(UUID transferId) {
		return TransferStatus.valueOf(jdbcTemplate.queryForObject(
				"SELECT status FROM transfers WHERE id = ?", String.class, transferId));
	}

	protected BigDecimal readBalance(UUID accountId) {
		return jdbcTemplate.queryForObject(
				"SELECT balance FROM accounts WHERE id = ?", BigDecimal.class, accountId);
	}

	protected String newIdempotencyKey() {
		return UUID.randomUUID().toString();
	}

	protected <T> T read(MvcResult result, Class<T> type) {
		try {
			return objectMapper.readValue(
					result.getResponse().getContentAsString(StandardCharsets.UTF_8), type);
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot read response body as " + type.getSimpleName(), ex);
		}
	}
}
