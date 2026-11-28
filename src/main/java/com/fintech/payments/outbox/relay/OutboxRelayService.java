package com.fintech.payments.outbox.relay;

import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.outbox.domain.OutboxMessage;
import com.fintech.payments.outbox.domain.OutboxStatus;
import com.fintech.payments.outbox.repository.OutboxMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Публикация строк outbox в Kafka.
 *
 * Транзакционная граница — весь батч, взятый одним SELECT ... FOR UPDATE SKIP LOCKED.
 * Такой выбор сделан осознанно, вместе с компромиссом:
 *   - плюс: отметка PUBLISHED коммитится вместе с фактом отправки, поэтому «отправил,
 *     но не отметил» возможно только при падении процесса между ack брокера и коммитом
 *     (редкое окно) — это и есть неизбежный at-least-once outbox;
 *   - минус: строка заблокирована на время сетевого вызова. Батч ограничен
 *     batchSize, а недоступный брокер отсекается sendTimeout'ом, поэтому блокировка
 *     не «вечная». Более тонкий вариант (claim-токен и три фазы) для пет-проекта
 *     избыточен и разбирается в README.
 *
 * Публикация синхронная (.get с таймаутом): без ответа брокера нельзя решить,
 * чем закончилась попытка, а значит нельзя ни пометить строку, ни посчитать backoff.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxRelayService {

	public static final String RESULT_PUBLISHED = "published";
	public static final String RESULT_RETRIED = "retried";
	public static final String RESULT_DEAD = "dead";

	/**
	 * Потолок для показателя степени: 2^10 = 1024 * initialBackoff уже уходит
	 * за maxBackoff, дальнейшие сдвиги бессмысленны и рискуют переполнением.
	 */
	private static final int MAX_BACKOFF_SHIFT = 10;

	private final OutboxMessageRepository outboxMessageRepository;
	private final KafkaTemplate<String, String> outboxKafkaTemplate;
	private final OutboxProperties properties;
	private final PaymentsMetrics metrics;

	/**
	 * Итог одного тика. Нужен для логов и тестов: «selected > 0, published == 0»
	 * сразу говорит, что брокер недоступен, а не что очередь пуста.
	 */
	public record RelayResult(int selected, int published, int retried, int dead) {

		static RelayResult empty() {
			return new RelayResult(0, 0, 0, 0);
		}
	}

	@Transactional
	public RelayResult relayPending() {
		var batch = outboxMessageRepository.lockPendingBatch(properties.relay().batchSize());
		if (batch.isEmpty()) {
			return RelayResult.empty();
		}

		int published = 0;
		int retried = 0;
		int dead = 0;
		for (var message : batch) {
			try {
				publish(message);
				message.markPublished();
				published++;
				metrics.outboxEvent(RESULT_PUBLISHED);
			} catch (InterruptedException ex) {
				// Прерывание (остановка приложения) — не ошибка публикации: строку нельзя
				// портить backoff'ом. Возвращаем флаг потоку и выходим из батча.
				Thread.currentThread().interrupt();
				log.warn("Outbox relay interrupted: {} of {} messages published, the rest stays NEW",
						published, batch.size());
				break;
			} catch (Exception ex) {
				registerFailure(message, ex);
				if (message.isDead()) {
					dead++;
					metrics.outboxEvent(RESULT_DEAD);
				} else {
					retried++;
					metrics.outboxEvent(RESULT_RETRIED);
				}
			}
		}
		return new RelayResult(batch.size(), published, retried, dead);
	}

	/**
	 * Уборка опубликованных строк. Отдельная транзакция и отдельный тик:
	 * удаление не должно ни удлинять, ни откатывать публикацию.
	 */
	@Transactional
	public int deletePublishedBefore(Instant cutoff) {
		return outboxMessageRepository.deleteByStatusAndPublishedAtBefore(OutboxStatus.PUBLISHED, cutoff);
	}

	private void publish(OutboxMessage message) throws ExecutionException, InterruptedException, TimeoutException {
		// Payload уходит строкой: relay не парсит событие и не зависит от доменных
		// классов. На проводе это те же JSON-байты, что раньше отправлял JsonSerializer.
		outboxKafkaTemplate
				.send(message.getTopic(), message.getMessageKey(), message.getPayload())
				.get(properties.relay().sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
	}

	private void registerFailure(OutboxMessage message, Exception ex) {
		var attempt = message.getAttempts() + 1;
		var maxAttempts = properties.relay().maxAttempts();
		var error = describe(ex);
		message.registerFailure(error, Instant.now().plus(backoff(attempt)), maxAttempts);

		if (message.isDead()) {
			log.error("Outbox message {} ({} for {}) parked as FAILED after {} attempts: {}",
					message.getId(), message.getEventType(), message.getAggregateId(), attempt, error);
		} else {
			log.warn("Outbox message {} ({} for {}) not published, attempt {}/{}: {}",
					message.getId(), message.getEventType(), message.getAggregateId(), attempt, maxAttempts, error);
		}
	}

	/**
	 * Экспоненциальный backoff: initial, 2x, 4x ... не выше maxBackoff.
	 * Без него недоступный брокер превратил бы каждый тик в повторную попытку
	 * по всем строкам — нагрузка на брокер и шум в логах.
	 */
	private Duration backoff(int attempt) {
		var multiplier = 1L << Math.min(attempt - 1, MAX_BACKOFF_SHIFT);
		var backoff = properties.relay().initialBackoff().multipliedBy(multiplier);
		return backoff.compareTo(properties.relay().maxBackoff()) > 0
				? properties.relay().maxBackoff()
				: backoff;
	}

	/**
	 * ExecutionException оборачивает реальную причину отказа брокера — именно она
	 * полезна оператору в last_error. Текст исключения может быть null
	 * (например, у TimeoutException), поэтому есть fallback на класс.
	 */
	private static String describe(Exception ex) {
		var cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
		var message = cause.getMessage();
		return message == null || message.isBlank() ? cause.getClass().getName() : message;
	}
}
