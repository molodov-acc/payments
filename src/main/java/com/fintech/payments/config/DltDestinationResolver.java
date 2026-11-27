package com.fintech.payments.config;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;

import java.util.function.BiFunction;

/**
 * Определяет, в какой топик и партицию публиковать сообщение, которое не удалось
 * обработать после всех повторов.
 *
 * Партиция -1 означает «партицию выберет продюсер по ключу». Ключ события — transferId,
 * поэтому DLT-копия попадёт в ту же партицию, что и оригинал (у DLT-топика то же число
 * партиций), и события одного перевода сохранят относительный порядок и в DLT.
 *
 * Резолвер вынесен в отдельный класс, чтобы правило «куда уходит ядовитое сообщение»
 * можно было проверить юнит-тестом без запуска брокера.
 */
public class DltDestinationResolver implements BiFunction<ConsumerRecord<?, ?>, Exception, TopicPartition> {

	private final String dltTopic;

	public DltDestinationResolver(String dltTopic) {
		this.dltTopic = dltTopic;
	}

	@Override
	public TopicPartition apply(ConsumerRecord<?, ?> record, Exception exception) {
		return new TopicPartition(dltTopic, -1);
	}
}
