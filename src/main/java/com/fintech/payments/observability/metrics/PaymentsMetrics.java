package com.fintech.payments.observability.metrics;

import com.fintech.payments.fraud.domain.FraudDecision;
import com.fintech.payments.review.domain.ReviewAction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

/**
 * Бизнес-метрики сервиса в одном месте.
 *
 * Почему отдельный компонент, а не MeterRegistry в каждом сервисе:
 *   - имена и теги заданы один раз: опечатка в теге не создаст новую серию;
 *   - сервисы не знают про Micrometer, их тесты не тянут метрики;
 *   - набор значений тегов ограничен enum'ами — ни id перевода, ни счёта,
 *     ни суммы сюда не попадут, иначе cardinality взорвёт Prometheus.
 *
 * Счётчики не участвуют в транзакциях БД: increment() внутри откатившейся
 * транзакции всё равно увеличит метрику. Поэтому вызываем их на границе
 * операции (facade/decorator), где известно итоговое решение.
 */
@Component
@RequiredArgsConstructor
public class PaymentsMetrics {

	public static final String TRANSFER_REQUESTS = "payments.transfer.requests";
	public static final String FRAUD_DECISIONS = "payments.fraud.decisions";
	public static final String TRANSFER_EXECUTION_TIME = "payments.transfer.execution.time";
	public static final String TRANSFER_FAILURES = "payments.transfer.failures";
	public static final String REVIEW_DECISIONS = "payments.review.decisions";
	public static final String DLT_PUBLICATIONS = "payments.dlt.publications";
	public static final String DLT_REPLAYS = "payments.dlt.replays";
	public static final String OUTBOX_EVENTS = "payments.outbox.events";

	private final MeterRegistry registry;

	/**
	 * result=created — новый перевод, result=replayed — повтор по Idempotency-Key.
	 */
	public void transferRequested(boolean replayed) {
		counter(TRANSFER_REQUESTS, "Transfer creation requests",
				"result", replayed ? "replayed" : "created").increment();
	}

	/**
	 * Решение антифрода. Тег — только значение enum'а, без причины и id перевода.
	 */
	public void fraudDecision(FraudDecision decision) {
		counter(FRAUD_DECISIONS, "Fraud decisions",
				"decision", decision.name().toLowerCase(Locale.ROOT)).increment();
	}

	/**
	 * Действие ревьюера; исход исполнения считается отдельной метрикой.
	 */
	public void reviewDecision(ReviewAction action) {
		counter(REVIEW_DECISIONS, "Manual review decisions",
				"action", action.name().toLowerCase(Locale.ROOT)).increment();
	}

	/**
	 * Время исполнения перевода. Замеряется снаружи @Transactional-бина,
	 * поэтому включает commit/flush — самую дорогую часть операции с блокировками.
	 */
	public void transferExecutionFinished(Duration duration, String result) {
		Timer.builder(TRANSFER_EXECUTION_TIME)
				.description("Transfer execution time including transaction commit")
				.tag("result", result)
				.register(registry)
				.record(duration);
	}

	/**
	 * Бизнес-отказ исполнения: причина — короткий whitelist, а не текст исключения.
	 */
	public void transferFailure(String reason) {
		counter(TRANSFER_FAILURES, "Transfer execution failures", "reason", reason).increment();
	}

	/**
	 * Публикация в DLT: deserialization — битый payload, exception — ошибка обработчика.
	 */
	public void dltPublished(String reason) {
		counter(DLT_PUBLICATIONS, "Messages published to dead letter topic", "reason", reason).increment();
	}

	/**
	 * Исход операторского replay DLT (тег outcome — значение enum'а, не текст ошибки).
	 * Считаем только реальные прогоны: dry-run ничего не меняет и в метрику не попадает,
	 * иначе «сколько сообщений вернули в работу» было бы не отличить от «сколько посмотрели».
	 */
	public void dltReplay(String outcome) {
		counter(DLT_REPLAYS, "DLT records processed by admin replay", "outcome", outcome).increment();
	}

	/**
	 * Исход публикации одной строки outbox: published / retried / dead.
	 * Тег — фиксированный набор значений из OutboxRelayService, без id и топика:
	 * серий ровно три, кардинальность не растёт.
	 *
	 * Счётчик инкрементится внутри транзакции релея, поэтому при откате коммита
	 * метрика «опубликовано» останется увеличенной — это осознанно: нас интересует
	 * факт отправки в брокер, а не факт коммита отметки в БД.
	 */
	public void outboxEvent(String result) {
		counter(OUTBOX_EVENTS, "Outbox relay publication outcomes", "result", result).increment();
	}

	private Counter counter(String name, String description, String tagName, String tagValue) {
		return Counter.builder(name)
				.description(description)
				.tag(tagName, tagValue)
				.register(registry);
	}
}
