package com.fintech.payments.admin.dlt.kafka;

/**
 * Публикация записи, возвращённой в «живой» топик.
 *
 * Интерфейс отделяет политику (что и когда переигрывать — DltReplayService)
 * от транспорта: в юнит-тестах сервиса можно проверить отчёт и решения,
 * не поднимая Kafka.
 */
public interface DltRecordPublisher {

	/**
	 * Отправляет исходные байты в {@code topic} под ключом {@code key}.
	 * Синхронно: отчёт оператору должен описывать факт, а не намерение.
	 *
	 * @throws DltPublishException если брокер не подтвердил запись
	 */
	void replay(String topic, String key, byte[] payload);
}
