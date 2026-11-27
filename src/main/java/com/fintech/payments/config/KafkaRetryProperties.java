package com.fintech.payments.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Параметры повторной обработки сообщений консьюмеров.
 *
 * max-retries — сколько повторов делать ПОСЛЕ первой неудачной попытки.
 * initial-interval и multiplier задают экспоненциальный рост паузы:
 * при значениях по умолчанию (1s, 2.0, 3 повтора) получается 1s -> 2s -> 4s.
 *
 * Почему max-retries ограничен снизу единицей: внутренняя реализация
 * {@code ExponentialBackOffWithMaxRetries} при 0 всё равно вернёт один интервал,
 * то есть «ноль повторов» такой настройкой не выражается. Лучше запретить значение
 * на старте, чем получить неожиданное поведение в рантайме.
 */
@Validated
@ConfigurationProperties(prefix = "app.kafka.retry")
public record KafkaRetryProperties(
		@Positive int maxRetries,
		@NotNull Duration initialInterval,
		double multiplier
) {

	@AssertTrue(message = "multiplier must be greater than 1.0 for exponential backoff")
	public boolean isMultiplierValid() {
		return multiplier > 1.0;
	}
}
