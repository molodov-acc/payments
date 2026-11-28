package com.fintech.payments.observability.health;

import com.fintech.payments.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Проверяет семантику проб на реальном контексте с Postgres и Kafka:
 *   - readiness = readinessState + db + kafka;
 *   - liveness = только процесс, без внешних зависимостей.
 *
 * Kafka-индикатор опрашивает AdminClient, поэтому readiness может быть DOWN
 * несколько секунд после старта контейнера — используем Awaitility,
 * а не фиксированный sleep.
 */
class HealthProbesIT extends AbstractIntegrationTest {

	@Test
	void readinessIncludesDatabaseAndKafka() {
		await().atMost(ASYNC_TIMEOUT)
				.pollInterval(POLL_INTERVAL)
				.untilAsserted(() -> mockMvc.perform(get("/actuator/health/readiness"))
						.andExpect(status().isOk())
						.andExpect(jsonPath("$.status").value("UP"))
						.andExpect(jsonPath("$.components.readinessState.status").value("UP"))
						.andExpect(jsonPath("$.components.db.status").value("UP"))
						.andExpect(jsonPath("$.components.kafka.status").value("UP"))
						.andExpect(jsonPath("$.components.kafka.details.nodes").value(1)));
	}

	@Test
	void livenessDoesNotDependOnExternalSystems() throws Exception {
		mockMvc.perform(get("/actuator/health/liveness"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("UP"))
				.andExpect(jsonPath("$.components.livenessState.status").value("UP"))
				.andExpect(jsonPath("$.components.db").doesNotExist())
				.andExpect(jsonPath("$.components.kafka").doesNotExist());
	}
}
