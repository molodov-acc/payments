package com.fintech.payments.outbox.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.outbox.domain.OutboxMessage;
import com.fintech.payments.outbox.dto.OutboxEvent;
import com.fintech.payments.outbox.repository.OutboxMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Запись намерения «отправить событие» в ту же транзакцию, что и изменение домена.
 *
 * Это единственный вход в outbox: никакой другой код не вставляет сюда строки,
 * поэтому атомарность «домен + событие» проверяется в одном месте.
 */
@Component
@RequiredArgsConstructor
public class OutboxWriter {

	private final OutboxMessageRepository outboxMessageRepository;
	private final ObjectMapper objectMapper;

	/**
	 * Propagation.MANDATORY — не украшение, а защита инварианта.
	 *
	 * Мандатная транзакция означает «я обязан быть вызван внутри уже открытой»:
	 * если кто-то позовёт append() без транзакции, Spring бросит
	 * IllegalTransactionStateException, и баг вылезет сразу на тестах. С REQUIRED
	 * (по умолчанию) вызов без транзакции молча создал бы свою — и событие
	 * оказалось бы закоммичено отдельно от домена, то есть ровно та потеря
	 * атомарности, от которой outbox и лечит.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public OutboxMessage append(OutboxEvent event) {
		var message = OutboxMessage.pending(
				event.eventType(),
				event.topic(),
				event.messageKey(),
				event.aggregateId(),
				serialize(event));
		return outboxMessageRepository.save(message);
	}

	/**
	 * Сериализация — часть записи в outbox, а не relay: в БД должно лежать ровно то,
	 * что уйдёт в брокер. Если payload не сериализуется, транзакция падает целиком —
	 * лучше отказать в создании перевода, чем закоммитить его без события.
	 */
	private String serialize(OutboxEvent event) {
		try {
			return objectMapper.writeValueAsString(event.payload());
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(
					"Cannot serialize outbox payload for %s".formatted(event.eventType()), ex);
		}
	}
}
