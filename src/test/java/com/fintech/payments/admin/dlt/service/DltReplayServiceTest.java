package com.fintech.payments.admin.dlt.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.admin.dlt.domain.DltReplayOutcome;
import com.fintech.payments.admin.dlt.dto.DltReplayRequest;
import com.fintech.payments.admin.dlt.kafka.DltPublishException;
import com.fintech.payments.admin.dlt.kafka.DltRecord;
import com.fintech.payments.admin.dlt.kafka.DltRecordPublisher;
import com.fintech.payments.admin.dlt.kafka.DltRecordReader;
import com.fintech.payments.admin.dlt.kafka.DltScan;
import com.fintech.payments.config.KafkaTopicsProperties;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Политика replay без Kafka: что публикуем, что пропускаем и как считаем отчёт.
 *
 * Здесь проверяются инварианты, ради которых шаг делался:
 * битый payload не публикуется, чужой kafka_dlt-original-topic игнорируется,
 * dry-run ничего не меняет, сбой одной публикации не отменяет отчёт по остальным.
 */
@ExtendWith(MockitoExtension.class)
class DltReplayServiceTest {

	private static final String TRANSFER_TOPIC = "transfer.initiated";
	private static final String DLT_TOPIC = "transfer.initiated.DLT";
	private static final int DEFAULT_LIMIT = 50;
	private static final int MAX_LIMIT = 500;

	@Mock
	private DltRecordReader reader;

	@Mock
	private DltRecordPublisher publisher;

	private ObjectMapper objectMapper;
	private SimpleMeterRegistry registry;
	private DltReplayService service;

	@BeforeEach
	void setUp() {
		objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
		registry = new SimpleMeterRegistry();
		service = new DltReplayService(
				reader,
				publisher,
				objectMapper,
				new KafkaTopicsProperties(TRANSFER_TOPIC, DLT_TOPIC),
				new DltReplayProperties(true, "secret", "payments-dlt-replay",
						Duration.ofMillis(50), Duration.ofSeconds(1), DEFAULT_LIMIT, MAX_LIMIT),
				new PaymentsMetrics(registry));
	}

	@Test
	void dryRunByDefaultReportsWithoutPublishing() throws Exception {
		var transferId = UUID.randomUUID();
		givenRecords(new DltRecord(1, 7, transferId.toString(), eventPayload(transferId),
				TRANSFER_TOPIC, "java.lang.IllegalStateException"));

		var report = service.replay(new DltReplayRequest(null, null));

		assertThat(report.dryRun()).isTrue();
		assertThat(report.scanned()).isEqualTo(1);
		assertThat(report.wouldReplay()).isEqualTo(1);
		assertThat(report.replayed()).isZero();
		assertThat(report.records().getFirst().outcome()).isEqualTo(DltReplayOutcome.WOULD_REPLAY);
		verifyNoInteractions(publisher);
		// dry-run не меняет мир — значит и метрики не двигает.
		assertThat(registry.find(PaymentsMetrics.DLT_REPLAYS).counter()).isNull();
	}

	@Test
	void realReplayRepublishesSameKeyAndOriginalPayload() throws Exception {
		var transferId = UUID.randomUUID();
		var payload = eventPayload(transferId);
		var key = "key-" + transferId;
		givenRecords(new DltRecord(2, 11, key, payload, TRANSFER_TOPIC, "java.lang.IllegalStateException"));

		var report = service.replay(new DltReplayRequest(10, false));

		assertThat(report.records().getFirst().outcome()).isEqualTo(DltReplayOutcome.REPLAYED);
		var payloadCaptor = ArgumentCaptor.forClass(byte[].class);
		verify(publisher).replay(eq(TRANSFER_TOPIC), eq(key), payloadCaptor.capture());
		// Публикуем байт-в-байт: пересборка JSON могла бы изменить представление суммы.
		assertThat(payloadCaptor.getValue()).isEqualTo(payload);
		assertThat(metric("replayed")).isEqualTo(1.0);
	}

	@Test
	void missingKeyFallsBackToTransferIdFromEvent() throws Exception {
		var transferId = UUID.randomUUID();
		givenRecords(new DltRecord(0, 1, null, eventPayload(transferId), TRANSFER_TOPIC, null));

		service.replay(new DltReplayRequest(5, false));

		// Без ключа запись ушла бы в случайную партицию и потеряла порядок по переводу.
		verify(publisher).replay(eq(TRANSFER_TOPIC), eq(transferId.toString()), org.mockito.ArgumentMatchers.any());
	}

	@Test
	void malformedPayloadIsSkippedAndNeverPublished() {
		var key = UUID.randomUUID().toString();
		givenRecords(new DltRecord(0, 3, key, "{not-a-json".getBytes(StandardCharsets.UTF_8),
				TRANSFER_TOPIC, "org.springframework.kafka.support.serializer.DeserializationException"));

		var report = service.replay(new DltReplayRequest(5, false));

		assertThat(report.records().getFirst().outcome()).isEqualTo(DltReplayOutcome.SKIPPED_MALFORMED);
		assertThat(report.skipped()).isEqualTo(1);
		// Иначе битый JSON ходил бы по кругу: DLT -> replay -> ошибка -> DLT.
		verifyNoInteractions(publisher);
		assertThat(metric("skipped_malformed")).isEqualTo(1.0);
	}

	@Test
	void foreignOriginalTopicIsSkippedBecauseHeadersComeFromData() throws Exception {
		var transferId = UUID.randomUUID();
		givenRecords(new DltRecord(0, 4, transferId.toString(), eventPayload(transferId),
				"some.other.topic", "java.lang.IllegalStateException"));

		var report = service.replay(new DltReplayRequest(5, false));

		assertThat(report.records().getFirst().outcome()).isEqualTo(DltReplayOutcome.SKIPPED_UNROUTABLE_TOPIC);
		assertThat(report.records().getFirst().originalTopic()).isEqualTo("some.other.topic");
		verifyNoInteractions(publisher);
	}

	@Test
	void publishFailureDoesNotStopOtherRecords() throws Exception {
		var firstId = UUID.randomUUID();
		var secondId = UUID.randomUUID();
		var firstKey = "fail-" + firstId;
		givenRecords(
				new DltRecord(0, 5, firstKey, eventPayload(firstId), TRANSFER_TOPIC, null),
				new DltRecord(0, 6, secondId.toString(), eventPayload(secondId), TRANSFER_TOPIC, null));
		doThrow(new DltPublishException("broker down", null))
				.when(publisher).replay(eq(TRANSFER_TOPIC), eq(firstKey), org.mockito.ArgumentMatchers.any());

		var report = service.replay(new DltReplayRequest(5, false));

		assertThat(report.records())
				.extracting(record -> record.outcome())
				.containsExactly(DltReplayOutcome.SEND_FAILED, DltReplayOutcome.REPLAYED);
		assertThat(report.failed()).isEqualTo(1);
		assertThat(report.replayed()).isEqualTo(1);
	}

	@Test
	void limitIsClampedToConfiguredMaximum() {
		when(reader.scan(anyInt())).thenReturn(new DltScan(List.of(), false));

		service.replay(new DltReplayRequest(MAX_LIMIT + 1000, true));
		verify(reader).scan(MAX_LIMIT);

		service.replay(new DltReplayRequest(null, true));
		verify(reader).scan(DEFAULT_LIMIT);
	}

	@Test
	void truncatedScanIsRepeatedInReport() {
		when(reader.scan(anyInt())).thenReturn(new DltScan(List.of(), true));

		var report = service.replay(new DltReplayRequest(1, true));

		// Оператор должен видеть, что в DLT остались записи за пределами limit.
		assertThat(report.truncated()).isTrue();
	}

	private void givenRecords(DltRecord... records) {
		when(reader.scan(anyInt())).thenReturn(new DltScan(List.of(records), false));
	}

	private byte[] eventPayload(UUID transferId) throws Exception {
		var event = new TransferInitiatedEvent(transferId, UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("150.00"), "RUB", Instant.parse("2026-11-28T12:00:00Z"));
		return objectMapper.writeValueAsBytes(event);
	}

	private double metric(String outcome) {
		return registry.get(PaymentsMetrics.DLT_REPLAYS)
				.tag("outcome", outcome)
				.counter()
				.count();
	}
}
