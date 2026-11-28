package com.fintech.payments.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

/**
 * Инфраструктура интеграционных тестов: настоящие Postgres и Kafka в контейнерах.
 *
 * Версии образов зафиксированы и совпадают с docker-compose.yml: тест проверяет
 * ту же среду, в которой приложение запускается локально. Тег "latest" запрещён —
 * иначе сборка перестаёт быть воспроизводимой.
 *
 * Почему @Bean, а не static-поле с @Container: контейнеры создаются как бины
 * контекста, и TestcontainersLifecycleBeanPostProcessor (spring-boot-testcontainers)
 * стартует их ДО того, как DataSource/KafkaAdmin начнут подключаться. Порядок
 * детерминирован, без «повезло с инициализацией класса».
 *
 * @ServiceConnection заменяет @DynamicPropertySource: Boot сам публикует
 * JdbcConnectionDetails и KafkaConnectionDetails, поэтому в application-it.yaml
 * нет ни URL, ни bootstrap-servers, ни логинов.
 *
 * org.testcontainers.kafka.KafkaContainer (Apache, KRaft) — единственный вариант,
 * для которого в Boot 3.5 есть KafkaConnectionDetails factory; устаревший
 * org.testcontainers.containers.KafkaContainer (Confluent) идёт deprecated-путём.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:16-alpine");
	static final DockerImageName KAFKA_IMAGE = DockerImageName.parse("apache/kafka:3.9.1");

	/**
	 * Первый запуск Kafka в контейнере может занять больше минуты (особенно на macOS),
	 * дефолтных 60 секунд мало.
	 */
	private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(2);

	@Bean
	@ServiceConnection
	PostgreSQLContainer<?> postgresContainer() {
		return new PostgreSQLContainer<>(POSTGRES_IMAGE)
				.withStartupTimeout(STARTUP_TIMEOUT);
	}

	@Bean
	@ServiceConnection
	KafkaContainer kafkaContainer() {
		return new KafkaContainer(KAFKA_IMAGE)
				.withStartupTimeout(STARTUP_TIMEOUT);
	}
}
