package com.fintech.payments.outbox.relay;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Триггеры outbox: публикация и уборка. Вся логика — в сервисе, потому что
 * @Scheduled-метод и @Transactional-метод должны жить в разных бинах:
 * вызов помеченного метода изнутри самого класса (self-invocation) идёт мимо прокси,
 * и транзакция не открылась бы вообще.
 *
 * @ConditionalOnProperty(app.outbox.relay.enabled) — kill switch: при false бин
 * не создаётся, расписание не регистрируется, приложение продолжает работать
 * (строки просто копятся в outbox).
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.outbox.relay", name = "enabled", havingValue = "true",
		matchIfMissing = true)
public class OutboxRelayScheduler {

	private final OutboxRelayService outboxRelayService;
	private final OutboxProperties properties;

	/**
	 * fixedDelay (а не fixedRate): следующий тик считается от конца предыдущего,
	 * поэтому медленный брокер не приведёт к наложению тиков. Первый тик выполняется
	 * сразу после старта — это же и «дренаж» накопившегося за время простоя.
	 *
	 * Строка формата "1s" поддерживается Spring 6.2 (DurationFormatterUtils).
	 */
	@Scheduled(fixedDelayString = "${app.outbox.relay.interval:1s}")
	public void relayPending() {
		try {
			var result = outboxRelayService.relayPending();
			if (result.selected() > 0) {
				log.info("Outbox relay: selected={} published={} retried={} parked={}",
						result.selected(), result.published(), result.retried(), result.dead());
			}
		} catch (RuntimeException ex) {
			// Планировщик не должен умирать: упавшая транзакция откатилась,
			// строки остались NEW и будут взяты на следующем тике.
			log.error("Outbox relay tick failed", ex);
		}
	}

	@Scheduled(fixedDelayString = "${app.outbox.cleanup.interval:1h}",
			initialDelayString = "${app.outbox.cleanup.initial-delay:5m}")
	public void cleanup() {
		if (!properties.cleanup().enabled()) {
			return;
		}
		try {
			var cutoff = Instant.now().minus(properties.cleanup().retention());
			var deleted = outboxRelayService.deletePublishedBefore(cutoff);
			if (deleted > 0) {
				log.info("Outbox cleanup: deleted {} published messages older than {}", deleted, cutoff);
			}
		} catch (RuntimeException ex) {
			log.error("Outbox cleanup failed", ex);
		}
	}
}
