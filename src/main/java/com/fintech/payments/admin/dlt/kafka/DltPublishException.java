package com.fintech.payments.admin.dlt.kafka;

/**
 * Брокер не подтвердил публикацию записи при replay.
 *
 * Отдельный тип, а не KafkaException: сервис маппит именно эту ошибку в исход
 * SEND_FAILED отчёта и продолжает обработку остальных записей. Исключение
 * транспорта наружу (в HTTP-ответ 500) не выходит — частичный успех важнее.
 */
public class DltPublishException extends RuntimeException {

	public DltPublishException(String message, Throwable cause) {
		super(message, cause);
	}
}
