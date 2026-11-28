package com.fintech.payments.observability.health;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

/**
 * Реализация пробы через AdminClient.
 *
 * Адрес брокера берётся из KafkaAdmin: Boot применяет к нему KafkaConnectionDetails,
 * поэтому в интеграционных тестах проба смотрит в контейнер, а не в localhost:9092.
 *
 * Клиент создаётся один раз (синглтон-бин) и закрывается при остановке контекста:
 * создавать AdminClient на каждый health-check дорого. Таймауты короткие —
 * health-эндпоинт обязан отвечать быстро, иначе сам превращается в источник сбоев.
 */
@Component
public class KafkaAdminClientProbe implements KafkaClusterProbe, AutoCloseable {

	private static final Duration DESCRIBE_TIMEOUT = Duration.ofSeconds(2);

	private final AdminClient adminClient;

	public KafkaAdminClientProbe(KafkaAdmin kafkaAdmin) {
		var config = new HashMap<>(kafkaAdmin.getConfigurationProperties());
		config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) DESCRIBE_TIMEOUT.toMillis());
		config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) DESCRIBE_TIMEOUT.toMillis());
		config.put(AdminClientConfig.CLIENT_ID_CONFIG, "payments-health-probe");
		this.adminClient = AdminClient.create(config);
	}

	@Override
	public int nodes() {
		try {
			return adminClient.describeCluster()
					.nodes()
					.get(DESCRIBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
					.size();
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Kafka health probe was interrupted", ex);
		} catch (Exception ex) {
			throw new IllegalStateException("Kafka cluster is not reachable", ex);
		}
	}

	@Override
	public void close() {
		adminClient.close(Duration.ofSeconds(1));
	}
}
