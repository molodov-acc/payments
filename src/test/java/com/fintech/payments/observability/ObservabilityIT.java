package com.fintech.payments.observability;

import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.support.AbstractIntegrationTest;
import com.fintech.payments.transfer.domain.TransferStatus;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозная проверка observability: метрики пишутся из реального бизнес-потока
 * (REST -> Kafka -> антифрод -> исполнение), а Actuator отдаёт их в Prometheus-формате.
 *
 * Счётчики живут в общем контексте тестов и не очищаются TRUNCATE'ом,
 * поэтому проверяем «>= 1», а не точное значение: тест не зависит от порядка классов.
 */
class ObservabilityIT extends AbstractIntegrationTest {

	@Autowired
	private MeterRegistry meterRegistry;

	@Test
	void recordsTransferMetricsAndExposesPrometheusEndpoint() throws Exception {
		var source = createAccount("metrics-source", "500.00");
		var target = createAccount("metrics-target", "0.00");
		// Счётчик отказов мог появиться в других IT (общий контекст), поэтому
		// проверяем не «метрики нет», а «наша операция её не увеличила».
		var failuresBefore = totalFailures();

		var transferId = createTransfer(source, target, "100.00", newIdempotencyKey());
		awaitTransferStatus(transferId, TransferStatus.COMPLETED);

		assertThat(counter("payments.transfer.requests", "result", "created"))
				.isGreaterThanOrEqualTo(1.0);
		assertThat(counter("payments.fraud.decisions", "decision", "approve"))
				.isGreaterThanOrEqualTo(1.0);
		// Публикация идёт через outbox-relay: именно он считает исход публикации.
		assertThat(counter(PaymentsMetrics.OUTBOX_EVENTS, "result", "published"))
				.isGreaterThanOrEqualTo(1.0);
		assertThat(meterRegistry.get("payments.transfer.execution.time")
				.tag("result", "success")
				.timer()
				.count())
				.isGreaterThanOrEqualTo(1);
		assertThat(totalFailures())
				.as("успешный перевод не должен считаться отказом")
				.isEqualTo(failuresBefore);

		mockMvc.perform(get("/actuator/prometheus"))
				.andExpect(status().isOk())
				.andExpect(content().string(containsString("payments_transfer_requests_total")))
				.andExpect(content().string(containsString("payments_fraud_decisions_total")))
				.andExpect(content().string(containsString("payments_outbox_events_total")))
				.andExpect(content().string(containsString("payments_transfer_execution_time_seconds")));

		mockMvc.perform(get("/actuator/metrics/payments.transfer.requests"))
				.andExpect(status().isOk());
	}

	private double counter(String name, String tagName, String tagValue) {
		return meterRegistry.get(name).tag(tagName, tagValue).counter().count();
	}

	private double totalFailures() {
		return meterRegistry.find("payments.transfer.failures").counters().stream()
				.mapToDouble(io.micrometer.core.instrument.Counter::count)
				.sum();
	}
}
