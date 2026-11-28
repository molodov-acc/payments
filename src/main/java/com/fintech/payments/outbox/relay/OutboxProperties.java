package com.fintech.payments.outbox.relay;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Настройки outbox: relay (публикация) и cleanup (уборка опубликованных строк).
 *
 * Значения по умолчанию прописаны в компактных конструкторах, а не только в yaml:
 * юнит-тесты и профили без секции app.outbox получают предсказуемое поведение.
 * Приоритет всё равно у yaml — он перекрывает дефолты.
 */
@ConfigurationProperties(prefix = "app.outbox")
public record OutboxProperties(Relay relay, Cleanup cleanup) {

	/**
	 * enabled        — kill switch планировщика: выключенный relay ничего не публикует,
	 *                  строки копятся в outbox и уйдут в брокер после включения;
	 * interval       — период опроса; он же верхняя граница задержки доставки события;
	 * batchSize      — сколько строк берём за один тик (короткая транзакция и короткие блокировки);
	 * sendTimeout    — сколько ждём ack брокера: публикация синхронная, иначе нельзя
	 *                  решить, помечать строку PUBLISHED или ретраить;
	 * maxAttempts    — после этого числа неудач строка паркуется в FAILED;
	 * initialBackoff — пауза перед вторым заходом; дальше удваивается до maxBackoff.
	 */
	public record Relay(
			boolean enabled,
			Duration interval,
			int batchSize,
			Duration sendTimeout,
			int maxAttempts,
			Duration initialBackoff,
			Duration maxBackoff
	) {

		public Relay {
			interval = interval == null ? Duration.ofSeconds(1) : interval;
			batchSize = batchSize <= 0 ? 50 : batchSize;
			sendTimeout = sendTimeout == null ? Duration.ofSeconds(5) : sendTimeout;
			maxAttempts = maxAttempts <= 0 ? 10 : maxAttempts;
			initialBackoff = initialBackoff == null ? Duration.ofSeconds(5) : initialBackoff;
			maxBackoff = maxBackoff == null ? Duration.ofMinutes(5) : maxBackoff;
		}
	}

	/**
	 * retention — сколько хранить PUBLISHED-строки. FAILED не удаляются никогда:
	 * это очередь на ручной разбор, а не мусор.
	 */
	public record Cleanup(
			boolean enabled,
			Duration interval,
			Duration initialDelay,
			Duration retention
	) {

		public Cleanup {
			interval = interval == null ? Duration.ofHours(1) : interval;
			initialDelay = initialDelay == null ? Duration.ofMinutes(5) : initialDelay;
			retention = retention == null ? Duration.ofDays(7) : retention;
		}
	}

	public OutboxProperties {
		relay = relay == null ? new Relay(true, null, 0, null, 0, null, null) : relay;
		cleanup = cleanup == null ? new Cleanup(true, null, null, null) : cleanup;
	}
}
