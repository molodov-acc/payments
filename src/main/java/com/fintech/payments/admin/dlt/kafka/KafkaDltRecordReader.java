package com.fintech.payments.admin.dlt.kafka;

import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.config.KafkaTopicsProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Чтение DLT напрямую через KafkaConsumer.
 *
 * Почему не второй @KafkaListener: слушатель живёт своим жизненным циклом
 * (старт/стоп, перебалансировки, коммиты), а replay — это разовое действие оператора
 * с синхронным ответом. Consumer, созданный на время запроса, проще контролировать:
 * мы точно знаем, с какого offset'а читаем и что ничего не коммитим.
 *
 * KafkaConsumer не потокобезопасен, поэтому он создаётся внутри метода и закрывается
 * try-with-resources — никакого общего состояния между запросами нет.
 *
 * Ограничение: нет аутентификации Kafka (проект учебный, брокер без SASL), но адрес и
 * security.protocol берутся из KafkaConnectionDetails — при переезде на managed Kafka
 * правок здесь не потребуется.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KafkaDltRecordReader implements DltRecordReader {

	/**
	 * Таймаут запроса метаданных нельзя брать из pollTimeout: 1s не хватает на первый
	 * запрос к холодному брокеру. Дефолтные 60s (default.api.timeout.ms) — слишком долго
	 * для синхронного HTTP: при лежащем брокере оператор ждал бы минуту.
	 */
	private static final Duration METADATA_TIMEOUT = Duration.ofSeconds(10);

	private final KafkaProperties kafkaProperties;
	private final KafkaConnectionDetails connectionDetails;
	private final KafkaTopicsProperties topics;
	private final DltReplayProperties properties;

	@Override
	public DltScan scan(int limit) {
		var topic = topics.transferInitiatedDlt();
		var config = KafkaConsumerSupport.consumerProperties(
				kafkaProperties, connectionDetails, properties.consumerGroup());

		try (var consumer = new KafkaConsumer<String, byte[]>(
				config, new StringDeserializer(), new ByteArrayDeserializer())) {

			var partitions = partitionsOf(consumer, topic);
			if (partitions.isEmpty()) {
				log.warn("DLT {} has no partitions yet — nothing to replay", topic);
				return new DltScan(List.of(), false);
			}

			// assign + seekToBeginning вместо subscribe: подписка отдала бы партиции
			// по группе и читала новые записи, а replay должен видеть историю DLT.
			consumer.assign(partitions);
			consumer.seekToBeginning(partitions);

			// endOffsets — «где кончается лог» на момент старта. Снимаем до poll:
			// каждый poll двигает position, и это условие окончания стало бы ложным.
			var endOffsets = consumer.endOffsets(partitions, properties.pollTimeout());

			var records = new ArrayList<DltRecord>(Math.min(limit, properties.maxLimit()));
			var stoppedMidBatch = false;

			while (records.size() < limit) {
				var batch = consumer.poll(properties.pollTimeout());
				if (batch.isEmpty()) {
					if (drained(consumer, partitions, endOffsets)) {
						break;
					}
					continue;
				}
				for (var record : batch) {
					if (records.size() == limit) {
						// Лимит кончился посреди пачки: записи уже «прочитаны» клиентом,
						// position сдвинулся, но мы их не вернули — это и есть truncated.
						stoppedMidBatch = true;
						break;
					}
					records.add(toDltRecord(record));
				}
			}

			var truncated = records.size() == limit
					&& (stoppedMidBatch || !drained(consumer, partitions, endOffsets));
			log.info("DLT scan: topic={} partitions={} scanned={} truncated={}",
					topic, partitions.size(), records.size(), truncated);
			return new DltScan(List.copyOf(records), truncated);
		}
	}

	private static List<TopicPartition> partitionsOf(KafkaConsumer<String, byte[]> consumer, String topic) {
		return consumer.partitionsFor(topic, METADATA_TIMEOUT).stream()
				.map(info -> new TopicPartition(info.topic(), info.partition()))
				.toList();
	}

	private static boolean drained(KafkaConsumer<String, byte[]> consumer,
			List<TopicPartition> partitions, Map<TopicPartition, Long> endOffsets) {
		for (var partition : partitions) {
			if (consumer.position(partition) < endOffsets.getOrDefault(partition, 0L)) {
				return false;
			}
		}
		return true;
	}

	private static DltRecord toDltRecord(ConsumerRecord<String, byte[]> record) {
		return new DltRecord(
				record.partition(),
				record.offset(),
				record.key(),
				record.value(),
				header(record, KafkaHeaders.DLT_ORIGINAL_TOPIC),
				header(record, KafkaHeaders.DLT_EXCEPTION_FQCN));
	}

	private static String header(ConsumerRecord<?, ?> record, String name) {
		var header = record.headers().lastHeader(name);
		return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
	}
}
