package com.fintech.payments.config;

import com.fintech.payments.observability.metrics.PaymentsMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.kafka.support.serializer.SerializationUtils;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Метрика DLT должна означать «копия действительно опубликована»:
 * инкремент идёт после успешного delegate.accept, а причина различает
 * битый payload и ошибку обработчика.
 */
class MetricsRecordingRecovererTest {

	private SimpleMeterRegistry registry;
	private PaymentsMetrics metrics;

	@BeforeEach
	void setUp() {
		registry = new SimpleMeterRegistry();
		metrics = new PaymentsMetrics(registry);
	}

	@Test
	void countsBusinessFailureAfterSuccessfulDelegation() {
		var record = record(null);
		var delegated = new AtomicBoolean();

		new MetricsRecordingRecoverer((failed, ex) -> delegated.set(true), metrics)
				.accept(record, new IllegalStateException("database is down"));

		assertThat(delegated).isTrue();
		assertThat(dltCount(MetricsRecordingRecoverer.REASON_EXCEPTION)).isEqualTo(1.0);
	}

	@Test
	void detectsDeserializationFailureByValueHeader() {
		var record = record(null);
		record.headers().add(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER, new byte[]{1});

		new MetricsRecordingRecoverer((failed, ex) -> { }, metrics)
				.accept(record, new IllegalStateException("listener failed"));

		assertThat(dltCount(MetricsRecordingRecoverer.REASON_DESERIALIZATION)).isEqualTo(1.0);
	}

	@Test
	void detectsDeserializationFailureByCauseChain() {
		var record = record(null);
		var deserialization = new DeserializationException(
				"bad json", "not-a-json".getBytes(), false, null);
		var wrapper = new IllegalStateException("listener failed", deserialization);

		new MetricsRecordingRecoverer((failed, ex) -> { }, metrics).accept(record, wrapper);

		assertThat(dltCount(MetricsRecordingRecoverer.REASON_DESERIALIZATION)).isEqualTo(1.0);
	}

	@Test
	void doesNotCountWhenDltPublicationFails() {
		var record = record(null);

		assertThatThrownBy(() -> new MetricsRecordingRecoverer(
				(failed, ex) -> {
					throw new IllegalStateException("broker is down");
				}, metrics)
				.accept(record, new IllegalStateException("database is down")))
				.hasMessage("broker is down");

		assertThat(registry.find(PaymentsMetrics.DLT_PUBLICATIONS).counter()).isNull();
	}

	private static ConsumerRecord<String, Object> record(Object value) {
		return new ConsumerRecord<>("transfer.initiated", 0, 1L, "transfer-1", value);
	}

	private double dltCount(String reason) {
		return registry.get(PaymentsMetrics.DLT_PUBLICATIONS)
				.tag("reason", reason)
				.counter()
				.count();
	}
}
