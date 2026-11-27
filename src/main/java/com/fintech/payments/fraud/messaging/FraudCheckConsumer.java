package com.fintech.payments.fraud.messaging;

import com.fintech.payments.fraud.service.FraudProcessingService;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Консьюмер события "перевод создан". Группа читает топик целиком (каждый перевод
 * обрабатывается один раз на группу); ключ события = transferId, поэтому все события
 * одного перевода попадают в одну партицию и обрабатываются по порядку.
 *
 * Группа, десериализатор и доверенные пакеты заданы в application.yaml:
 * spring.kafka.consumer.*. Тип события объявлен через spring.json.value.default.type,
 * потому что продюсер не пишет в сообщения FQCN (контракт — чистый JSON).
 *
 * Ошибки обрабатывает политика из KafkaErrorHandlingConfig: до трёх повторов
 * с паузами 1s/2s/4s, затем публикация в transfer.initiated.DLT.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FraudCheckConsumer {

	private final FraudProcessingService fraudProcessingService;

	@KafkaListener(topics = "${app.kafka.topics.transfer-initiated}")
	public void onTransferInitiated(TransferInitiatedEvent event) {
		log.info("Received TransferInitiated: transferId={}, amount={} {}",
				event.transferId(), event.amount(), event.currency());
		fraudProcessingService.process(event);
	}
}
