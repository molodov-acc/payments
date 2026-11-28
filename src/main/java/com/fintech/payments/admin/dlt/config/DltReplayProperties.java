package com.fintech.payments.admin.dlt.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Настройки операторского replay DLT.
 *
 * enabled       — kill switch: выключенный replay не публикует ничего и отвечает 503;
 * token         — общий секрет в заголовке X-Admin-Token (заглушка до Spring Security);
 * consumerGroup — отдельная группа «читателя DLT»; offset'ы не коммитятся;
 * pollTimeout   — сколько ждать пачку при чтении DLT; запрос синхронный, поэтому таймаут короткий;
 * sendTimeout   — сколько ждать подтверждения публикации одной записи;
 * defaultLimit  — сколько записей обрабатывать, если клиент не указал limit;
 * maxLimit      — верхняя граница: один HTTP-запрос не должен перелопачивать весь DLT.
 *
 * Значения по умолчанию заданы в компактном конструкторе, а не только в yaml:
 * так юнит-тесты и профили без этой секции получают предсказуемое поведение.
 */
@ConfigurationProperties(prefix = "app.admin.dlt-replay")
public record DltReplayProperties(
		boolean enabled,
		String token,
		String consumerGroup,
		Duration pollTimeout,
		Duration sendTimeout,
		int defaultLimit,
		int maxLimit
) {

	public DltReplayProperties {
		consumerGroup = consumerGroup == null || consumerGroup.isBlank() ? "payments-dlt-replay" : consumerGroup;
		pollTimeout = pollTimeout == null ? Duration.ofSeconds(1) : pollTimeout;
		sendTimeout = sendTimeout == null ? Duration.ofSeconds(5) : sendTimeout;
		defaultLimit = defaultLimit <= 0 ? 50 : defaultLimit;
		maxLimit = maxLimit <= 0 ? 500 : maxLimit;
	}
}
