package com.fintech.payments.admin.dlt.kafka;

import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.config.KafkaErrorHandlingConfig;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Публикация «возвращённой» записи существующим байтовым шаблоном DLT.
 *
 * Почему KafkaTemplate<String, byte[]>, а не JSON-шаблон:
 *   - payload уже проверен как валидный JSON, но публикуем именно исходные байты —
 *     deserialize+serialize мог бы изменить представление (порядок полей, BigDecimal
 *     как 100.00 или 1E+2) и сломать контракт, который читает антифрод;
 *   - шаблон собран с адресом из KafkaConnectionDetails (см. KafkaErrorHandlingConfig),
 *     поэтому в интеграционных тестах запись уходит в контейнер, а не в localhost:9092.
 *
 * ProducerRecord без заголовков: kafka_dlt-* в исходном топике — мусор, который
 * при следующем сбое превратился бы в двойной слой; exception-заголовок на «здоровой»
 * записи только путал бы при разборе инцидента.
 */
@Slf4j
@Component
public class KafkaDltRecordPublisher implements DltRecordPublisher {

	private final KafkaTemplate<String, byte[]> dltBytesTemplate;
	private final DltReplayProperties properties;

	public KafkaDltRecordPublisher(
			@Qualifier(KafkaErrorHandlingConfig.DLT_BYTES_TEMPLATE_BEAN) KafkaTemplate<String, byte[]> dltBytesTemplate,
			DltReplayProperties properties) {
		this.dltBytesTemplate = dltBytesTemplate;
		this.properties = properties;
	}

	@Override
	public void replay(String topic, String key, byte[] payload) {
		// partition = null: партицию выбирает продюсер по ключу. У DLT-топика столько же
		// партиций, что у исходного, поэтому запись вернётся в ту же партицию,
		// где жил оригинал, и порядок событий по transferId сохранится.
		var record = new ProducerRecord<>(topic, null, key, payload);
		try {
			dltBytesTemplate.send(record)
					.get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
			log.info("Replayed DLT record to {} (key={}, size={} bytes)", topic, key, payload.length);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new DltPublishException("Interrupted while publishing to " + topic, ex);
		} catch (ExecutionException | TimeoutException ex) {
			throw new DltPublishException("Broker did not acknowledge publish to " + topic, ex);
		}
	}
}
