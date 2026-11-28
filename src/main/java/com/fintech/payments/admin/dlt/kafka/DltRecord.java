package com.fintech.payments.admin.dlt.kafka;

/**
 * Запись, прочитанная из DLT, в объёме, достаточном для replay.
 *
 * payload — исходные байты, а не разобранный объект: пересборка JSON из
 * TransferInitiatedEvent потеряла бы поля, которых нет в текущей версии контракта.
 * partition/offset — «адрес» записи в DLT: оператор по нему понимает, что именно
 * попало в отчёт, ведь offset'ы не коммитятся и адрес не меняется между прогонами.
 *
 * originalTopic/exceptionClass берутся из заголовков, которые пишет
 * DeadLetterPublishingRecoverer (kafka_dlt-original-topic, kafka_dlt-exception-fqcn).
 */
public record DltRecord(
		int partition,
		long offset,
		String key,
		byte[] payload,
		String originalTopic,
		String exceptionClass
) {
}
