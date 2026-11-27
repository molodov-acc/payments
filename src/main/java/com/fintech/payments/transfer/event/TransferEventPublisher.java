package com.fintech.payments.transfer.event;

import com.fintech.payments.config.KafkaTopicsProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Отправка события в Kafka после коммита БД-транзакции.
 *
 * Почему не внутри транзакции: Kafka и PostgreSQL — разные системы, общей транзакции
 * нет (dual write). Если отправить событие до коммита, при откате БД консьюмер получит
 * событие о переводе, которого не существует. AFTER_COMMIT даёт at-most-once:
 * при падении между коммитом и отправкой событие потеряется — это осознанный компромисс,
 * полноценное решение (Transactional Outbox) вынесено в открытые вопросы.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TransferEventPublisher {

	private final KafkaTemplate<String, Object> kafkaTemplate;
	private final KafkaTopicsProperties topics;

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onTransferInitiated(TransferInitiatedEvent event) {
		var topic = topics.transferInitiated();
		// Ключ = transferId: события одного перевода всегда попадают в одну партицию,
		// значит обрабатываются по порядку.
		kafkaTemplate.send(topic, event.transferId().toString(), event)
				.whenComplete((result, ex) -> {
					if (ex != null) {
						log.error("Failed to publish {} for transfer {}", topic, event.transferId(), ex);
						return;
					}
					log.info("Published {} for transfer {} to partition {} offset {}",
							topic, event.transferId(),
							result.getRecordMetadata().partition(),
							result.getRecordMetadata().offset());
				});
	}
}
