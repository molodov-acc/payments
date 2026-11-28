package com.fintech.payments.observability.metrics;

import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.review.domain.ReviewAction;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Метрики проверяются на SimpleMeterRegistry: без Spring-контекста и без Prometheus.
 * Важно проверять именно теги, а не только счётчик: ошибка в теге не видна в
 * /actuator/metrics, но ломает дашборды и алерты.
 */
class PaymentsMetricsTest {

	private SimpleMeterRegistry registry;
	private PaymentsMetrics metrics;

	@BeforeEach
	void setUp() {
		registry = new SimpleMeterRegistry();
		metrics = new PaymentsMetrics(registry);
	}

	@Test
	void countsCreatedAndReplayedRequestsSeparately() {
		metrics.transferRequested(false);
		metrics.transferRequested(true);
		metrics.transferRequested(true);

		assertThat(counter(PaymentsMetrics.TRANSFER_REQUESTS, "result", "created")).isEqualTo(1.0);
		assertThat(counter(PaymentsMetrics.TRANSFER_REQUESTS, "result", "replayed")).isEqualTo(2.0);
	}

	@Test
	void countsFraudDecisionWithLowerCaseTag() {
		metrics.fraudDecision(FraudDecision.MANUAL_REVIEW);

		assertThat(counter(PaymentsMetrics.FRAUD_DECISIONS, "decision", "manual_review")).isEqualTo(1.0);
	}

	@Test
	void countsReviewDecisionWithLowerCaseTag() {
		metrics.reviewDecision(ReviewAction.REJECT);

		assertThat(counter(PaymentsMetrics.REVIEW_DECISIONS, "action", "reject")).isEqualTo(1.0);
	}

	@Test
	void recordsExecutionTimeAndResultTag() {
		metrics.transferExecutionFinished(Duration.ofMillis(5), "success");
		metrics.transferExecutionFinished(Duration.ofMillis(7), "failed");

		assertThat(timerCount("success")).isEqualTo(1);
		assertThat(timerCount("failed")).isEqualTo(1);
		assertThat(registry.get(PaymentsMetrics.TRANSFER_EXECUTION_TIME)
				.tag("result", "success").timer().totalTime(java.util.concurrent.TimeUnit.MILLISECONDS))
				.isGreaterThanOrEqualTo(5.0);
	}

	@Test
	void countsFailuresByReason() {
		metrics.transferFailure("insufficient_funds");
		metrics.transferFailure("technical");
		metrics.transferFailure("technical");

		assertThat(counter(PaymentsMetrics.TRANSFER_FAILURES, "reason", "insufficient_funds")).isEqualTo(1.0);
		assertThat(counter(PaymentsMetrics.TRANSFER_FAILURES, "reason", "technical")).isEqualTo(2.0);
	}

	@Test
	void countsDltPublicationsByReason() {
		metrics.dltPublished("deserialization");

		assertThat(counter(PaymentsMetrics.DLT_PUBLICATIONS, "reason", "deserialization")).isEqualTo(1.0);
	}

	@Test
	void countsOutboxOutcomesByResult() {
		metrics.outboxEvent("published");
		metrics.outboxEvent("published");
		metrics.outboxEvent("retried");

		assertThat(counter(PaymentsMetrics.OUTBOX_EVENTS, "result", "published")).isEqualTo(2.0);
		assertThat(counter(PaymentsMetrics.OUTBOX_EVENTS, "result", "retried")).isEqualTo(1.0);
	}

	private double counter(String name, String tagName, String tagValue) {
		return registry.get(name).tag(tagName, tagValue).counter().count();
	}

	private long timerCount(String result) {
		return registry.get(PaymentsMetrics.TRANSFER_EXECUTION_TIME)
				.tag("result", result)
				.timer()
				.count();
	}
}
