package com.fintech.payments.outbox.dto;

import java.util.UUID;

/**
 * Запрос на постановку события в outbox. Внутренний DTO: наружу (в HTTP) не выходит.
 *
 * payload — доменный объект события (например TransferInitiatedEvent). Сериализацию
 * в JSON делает OutboxWriter: доменный код не должен знать, как событие кодируется
 * на проводе, а relay — из каких классов оно собрано.
 *
 * messageKey и aggregateId для события перевода совпадают (transferId), но это разные
 * роли: ключ определяет партицию и порядок в Kafka, aggregateId — идентификатор
 * доменного объекта для операционного поиска.
 */
public record OutboxEvent(
		String eventType,
		String topic,
		String messageKey,
		UUID aggregateId,
		Object payload
) {
}
