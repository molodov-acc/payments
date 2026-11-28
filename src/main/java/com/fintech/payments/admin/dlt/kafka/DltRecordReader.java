package com.fintech.payments.admin.dlt.kafka;

/**
 * Чтение «ядовитых» записей из DLT.
 *
 * Интерфейс существует ради юнит-тестов сервиса: DltReplayService проверяется
 * на подставных записях (валидный JSON, битый JSON, чужой original-topic) без Kafka.
 * Реальная реализация — {@link KafkaDltRecordReader}.
 */
public interface DltRecordReader {

	/**
	 * Читает до {@code limit} записей с начала DLT.
	 * Повторный вызов видит те же записи: offset'ы не коммитятся (at-least-once).
	 */
	DltScan scan(int limit);
}
