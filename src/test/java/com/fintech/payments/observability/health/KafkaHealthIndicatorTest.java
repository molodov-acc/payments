package com.fintech.payments.observability.health;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Индикатор обязан всегда возвращать Health, а не бросать исключение:
 * иначе Actuator отдаст 500 вместо DOWN и не покажет остальные компоненты.
 */
class KafkaHealthIndicatorTest {

	@Test
	void reportsUpWithNodeCount() {
		var indicator = new KafkaHealthIndicator(() -> 3);

		var health = indicator.health();

		assertThat(health.getStatus()).isEqualTo(Status.UP);
		assertThat(health.getDetails()).containsEntry("nodes", 3);
	}

	@Test
	void reportsDownWhenClusterIsNotReachable() {
		KafkaClusterProbe failingProbe = () -> {
			throw new IllegalStateException("Kafka cluster is not reachable");
		};
		var indicator = new KafkaHealthIndicator(failingProbe);

		var health = indicator.health();

		assertThat(health.getStatus()).isEqualTo(Status.DOWN);
		assertThat(health.getDetails()).containsKey("error");
	}
}
