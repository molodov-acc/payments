package com.fintech.payments.observability.health;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Kafka в readiness-пробе: имя бина = имя health-компонента ("kafka"),
 * поэтому группа readiness может ссылаться на него строкой `kafka`.
 *
 * Почему Kafka не в liveness: недоступность брокера — это деградация сервиса,
 * а не повод его перезапускать. Readiness перестанет отдавать трафик,
 * и клиент получит 503 вместо PENDING-перевода, событие которого потеряется.
 */
@Component("kafka")
@RequiredArgsConstructor
public class KafkaHealthIndicator implements HealthIndicator {

	private final KafkaClusterProbe probe;

	@Override
	public Health health() {
		try {
			var nodes = probe.nodes();
			return Health.up()
					.withDetail("nodes", nodes)
					.build();
		} catch (RuntimeException ex) {
			// HealthIndicator не должен бросать исключение: иначе /health отдаст 500
			// вместо предсказуемого DOWN и остальные компоненты не будут проверены.
			return Health.down(ex).build();
		}
	}
}
