package com.fintech.payments.admin.dlt;

import com.fintech.payments.admin.dlt.domain.DltReplayOutcome;
import com.fintech.payments.admin.dlt.dto.DltRecordResult;
import com.fintech.payments.admin.dlt.dto.DltReplayRequest;
import com.fintech.payments.admin.dlt.dto.DltReplayResponse;
import com.fintech.payments.config.KafkaErrorHandlingConfig;
import com.fintech.payments.config.KafkaTopicsProperties;
import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.testcontainers.kafka.KafkaContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозной replay DLT на реальных Postgres и Kafka.
 *
 * Что проверяется, чего не могут проверить юнит-тесты:
 *   - чтение DLT «сырым» консьюмером (assign + seekToBeginning, без коммита offset'ов)
 *     действительно видит записи, которые кладёт DeadLetterPublishingRecoverer;
 *   - публикация возвращает событие в transfer.initiated без kafka_dlt-заголовков,
 *     и антифрод-консьюмер доводит застрявший перевод до COMPLETED;
 *   - битый payload не возвращается в топик;
 *   - токен проверяется настоящим HTTP-стеком (профиль it включает replay).
 *
 * Сценарий «застрявший перевод»: перевод есть в БД в статусе PENDING, а его событие
 * лежит в DLT — ровно то, что остаётся после бага в обработчике.
 *
 * В DLT контейнера накапливаются записи прошлых тестов (общий брокер), поэтому
 * утверждения ищут запись по ключу, а не полагаются на «единственную запись».
 */
class DltReplayIT extends AbstractIntegrationTest {

	private static final String ADMIN_TOKEN = "it-admin-token";
	private static final String EXCEPTION_FQCN = "java.lang.IllegalStateException";
	private static final int SCAN_LIMIT = 500;

	@Autowired
	@Qualifier(KafkaErrorHandlingConfig.DLT_BYTES_TEMPLATE_BEAN)
	private KafkaTemplate<String, byte[]> dltBytesTemplate;

	@Autowired
	private KafkaTopicsProperties topics;

	@Autowired
	private KafkaContainer kafkaContainer;

	@Test
	void dryRunReportsRecordWithoutPublishingIt() throws Exception {
		var transferId = UUID.randomUUID();
		seedDlt(transferId.toString(), eventPayload(transferId, UUID.randomUUID(), UUID.randomUUID(), "150.00"));

		var report = replay(true);

		assertThat(report.dryRun()).isTrue();
		assertThat(outcomeOf(report, transferId.toString())).isEqualTo(DltReplayOutcome.WOULD_REPLAY);
		// Главное свойство dry-run: в топик ничего не ушло.
		assertThat(findRecord(topics.transferInitiated(), transferId.toString(), Duration.ofSeconds(3))).isNull();
	}

	@Test
	void realReplayReturnsEventToOriginalTopicAndCompletesPendingTransfer() throws Exception {
		var source = createAccount("replay-source", "1000.00");
		var target = createAccount("replay-target", "0.00");
		var transferId = insertPendingTransfer(source, target, "150.00");
		var payload = eventPayload(transferId, source, target, "150.00");
		seedDlt(transferId.toString(), payload);

		var report = replay(false);

		assertThat(outcomeOf(report, transferId.toString())).isEqualTo(DltReplayOutcome.REPLAYED);

		awaitTransferStatus(transferId, TransferStatus.COMPLETED);
		assertThat(readBalance(source)).isEqualByComparingTo("850.00");
		assertThat(readBalance(target)).isEqualByComparingTo("150.00");

		var replayed = findRecord(topics.transferInitiated(), transferId.toString(), Duration.ofSeconds(10));
		assertThat(replayed).as("replayed event must be in the original topic").isNotNull();
		assertThat(new String(replayed.value(), StandardCharsets.UTF_8))
				.isEqualTo(new String(payload, StandardCharsets.UTF_8));
		// DLT-заголовки не должны переехать в живой топик.
		assertThat(replayed.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_TOPIC)).isNull();
		assertThat(replayed.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_FQCN)).isNull();
	}

	@Test
	void malformedPayloadIsSkippedAndNeverPublished() throws Exception {
		var key = UUID.randomUUID().toString();
		seedDlt(key, "{not-a-json".getBytes(StandardCharsets.UTF_8));

		var report = replay(false);

		assertThat(outcomeOf(report, key)).isEqualTo(DltReplayOutcome.SKIPPED_MALFORMED);
		assertThat(findRecord(topics.transferInitiated(), key, Duration.ofSeconds(3))).isNull();
	}

	@Test
	void wrongAdminTokenIsForbidden() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.header("X-Admin-Token", "definitely-wrong")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"dryRun\":true}")),
				HttpStatus.FORBIDDEN, "forbidden", "Forbidden");
	}

	private DltReplayResponse replay(boolean dryRun) throws Exception {
		var body = objectMapper.writeValueAsString(new DltReplayRequest(SCAN_LIMIT, dryRun));
		var result = mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.header("X-Admin-Token", ADMIN_TOKEN)
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(status().isOk())
				.andReturn();
		return read(result, DltReplayResponse.class);
	}

	/**
	 * Кладём в DLT запись с теми же заголовками, что пишет DeadLetterPublishingRecoverer:
	 * именно по kafka_dlt-original-topic сервис понимает, куда возвращать событие.
	 */
	private void seedDlt(String key, byte[] payload) {
		var headers = new RecordHeaders();
		headers.add(KafkaHeaders.DLT_ORIGINAL_TOPIC, topics.transferInitiated().getBytes(StandardCharsets.UTF_8));
		headers.add(KafkaHeaders.DLT_EXCEPTION_FQCN, EXCEPTION_FQCN.getBytes(StandardCharsets.UTF_8));
		try {
			dltBytesTemplate.send(new ProducerRecord<>(topics.transferInitiatedDlt(), null, key, payload, headers))
					.get(10, TimeUnit.SECONDS);
		} catch (Exception ex) {
			throw new IllegalStateException("Cannot seed DLT record", ex);
		}
	}

	private static DltReplayOutcome outcomeOf(DltReplayResponse report, String key) {
		return report.records().stream()
				.filter(record -> key.equals(record.key()))
				.map(DltRecordResult::outcome)
				.findFirst()
				.orElseThrow(() -> new AssertionError("No DLT record with key " + key + " in report " + report));
	}

	private byte[] eventPayload(UUID transferId, UUID fromAccountId, UUID toAccountId, String amount) throws Exception {
		return objectMapper.writeValueAsBytes(new TransferInitiatedEvent(transferId, fromAccountId, toAccountId,
				new BigDecimal(amount), "RUB", Instant.now()));
	}

	private UUID insertPendingTransfer(UUID fromAccountId, UUID toAccountId, String amount) {
		var transferId = UUID.randomUUID();
		jdbcTemplate.update("""
						INSERT INTO transfers (id, from_account_id, to_account_id, amount, currency, status, description)
						VALUES (?, ?, ?, ?, 'RUB', 'PENDING', 'stuck transfer replayed from DLT')
						""",
				transferId, fromAccountId, toAccountId, new BigDecimal(amount));
		return transferId;
	}

	/**
	 * Отдельная группа и earliest: DLT/топик уже содержат записи прошлых тестов,
	 * поэтому ищем запись по ключу, а не «первую попавшуюся».
	 */
	private ConsumerRecord<String, byte[]> findRecord(String topic, String key, Duration timeout) {
		var props = KafkaTestUtils.consumerProps(
				kafkaContainer.getBootstrapServers(), "replay-it-" + UUID.randomUUID(), "false");
		props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		var consumerFactory = new DefaultKafkaConsumerFactory<String, byte[]>(
				props, new StringDeserializer(), new ByteArrayDeserializer());

		var deadline = System.nanoTime() + timeout.toNanos();
		try (var consumer = consumerFactory.createConsumer()) {
			consumer.subscribe(List.of(topic));
			while (System.nanoTime() < deadline) {
				for (var record : KafkaTestUtils.getRecords(consumer, Duration.ofMillis(300))) {
					if (key.equals(record.key())) {
						return record;
					}
				}
			}
		}
		return null;
	}
}
