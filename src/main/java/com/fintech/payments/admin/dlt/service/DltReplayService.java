package com.fintech.payments.admin.dlt.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.admin.dlt.domain.DltReplayOutcome;
import com.fintech.payments.admin.dlt.dto.DltRecordResult;
import com.fintech.payments.admin.dlt.dto.DltReplayRequest;
import com.fintech.payments.admin.dlt.dto.DltReplayResponse;
import com.fintech.payments.admin.dlt.kafka.DltPublishException;
import com.fintech.payments.admin.dlt.kafka.DltRecord;
import com.fintech.payments.admin.dlt.kafka.DltRecordPublisher;
import com.fintech.payments.admin.dlt.kafka.DltRecordReader;
import com.fintech.payments.config.KafkaTopicsProperties;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Replay «ядовитых» сообщений: читает DLT, проверяет запись и возвращает её в исходный топик.
 *
 * Три инварианта, которые этот класс держит:
 *   1) битый payload не публикуется никогда — иначе DLT превращается в пинг-понг:
 *      deserialization-ошибка -> DLT -> replay -> deserialization-ошибка -> DLT;
 *   2) топик назначения берётся из заголовка, но только если он совпадает с нашим
 *      transfer.initiated: заголовки приходят из данных, а не из кода, и без проверки
 *      любой, кто положил запись в DLT, диктовал бы, в какой топик писать;
 *   3) dry-run ничего не публикует и не пишет метрики — «посмотреть» не меняет мир.
 *
 * Идемпотентность повторного replay обеспечена доменом, а не этим классом:
 * fraud_checks имеет UNIQUE(transfer_id) (решение переиспользуется), а
 * TransferExecutionService.execute для COMPLETED перевода — no-op.
 *
 * @Transactional здесь отсутствует осознанно: работа идёт с Kafka, откатывать
 * публикации нельзя, а БД в этом сценарии не участвует вовсе.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DltReplayService {

	private final DltRecordReader reader;
	private final DltRecordPublisher publisher;
	private final ObjectMapper objectMapper;
	private final KafkaTopicsProperties topics;
	private final DltReplayProperties properties;
	private final PaymentsMetrics metrics;

	public DltReplayResponse replay(DltReplayRequest request) {
		var dryRun = request.dryRun() == null || request.dryRun();
		var scan = reader.scan(resolveLimit(request.limit()));

		var results = scan.records().stream()
				.map(record -> process(record, dryRun))
				.toList();

		var response = new DltReplayResponse(
				dryRun,
				results.size(),
				count(results, DltReplayOutcome.REPLAYED),
				count(results, DltReplayOutcome.WOULD_REPLAY),
				count(results, DltReplayOutcome.SKIPPED_MALFORMED)
						+ count(results, DltReplayOutcome.SKIPPED_UNROUTABLE_TOPIC),
				count(results, DltReplayOutcome.SEND_FAILED),
				scan.truncated(),
				results);

		log.info("DLT replay finished: dryRun={} scanned={} replayed={} skipped={} failed={} truncated={}",
				response.dryRun(), response.scanned(), response.replayed(),
				response.skipped(), response.failed(), response.truncated());
		return response;
	}

	private DltRecordResult process(DltRecord record, boolean dryRun) {
		TransferInitiatedEvent event;
		try {
			event = objectMapper.readValue(record.payload(), TransferInitiatedEvent.class);
		} catch (IOException | IllegalArgumentException ex) {
			// IllegalArgumentException — null/пустой payload: парсинг не начинается вовсе.
			log.warn("DLT record partition={} offset={} is not a TransferInitiatedEvent — skip",
					record.partition(), record.offset());
			return finish(record, DltReplayOutcome.SKIPPED_MALFORMED, targetTopic(record), dryRun);
		}

		var target = targetTopic(record);
		if (!topics.transferInitiated().equals(target)) {
			log.warn("DLT record partition={} offset={} points to foreign topic {} — skip",
					record.partition(), record.offset(), target);
			return finish(record, DltReplayOutcome.SKIPPED_UNROUTABLE_TOPIC, target, dryRun);
		}

		if (dryRun) {
			return finish(record, DltReplayOutcome.WOULD_REPLAY, target, true);
		}

		try {
			publisher.replay(target, keyOf(record, event), record.payload());
			return finish(record, DltReplayOutcome.REPLAYED, target, false);
		} catch (DltPublishException ex) {
			// Одна неудачная публикация не должна отменять отчёт по остальным записям.
			log.warn("Broker rejected replayed record partition={} offset={}: {}",
					record.partition(), record.offset(), ex.getMessage());
			return finish(record, DltReplayOutcome.SEND_FAILED, target, false);
		}
	}

	private DltRecordResult finish(DltRecord record, DltReplayOutcome outcome, String target, boolean dryRun) {
		if (!dryRun) {
			metrics.dltReplay(outcome.name().toLowerCase(Locale.ROOT));
		}
		return new DltRecordResult(record.partition(), record.offset(), record.key(),
				outcome, target, record.exceptionClass());
	}

	/**
	 * Ключ DLT-записи — transferId, и он же определяет партицию. Если ключа нет
	 * (запись положили руками), берём transferId из самого события: без ключа
	 * событие ушло бы в случайную партицию и порядок по переводу потерялся бы.
	 */
	private static String keyOf(DltRecord record, TransferInitiatedEvent event) {
		return record.key() == null || record.key().isBlank()
				? event.transferId().toString()
				: record.key();
	}

	private String targetTopic(DltRecord record) {
		return record.originalTopic() == null || record.originalTopic().isBlank()
				? topics.transferInitiated()
				: record.originalTopic();
	}

	/**
	 * Верхняя граница защищает брокер и память приложения от «переиграть весь DLT
	 * одним запросом». При превышении лимит урезается, и это видно в truncated.
	 */
	private int resolveLimit(Integer requested) {
		if (requested == null) {
			return Math.min(properties.defaultLimit(), properties.maxLimit());
		}
		if (requested > properties.maxLimit()) {
			log.warn("Requested DLT replay limit {} exceeds max {} — clamped", requested, properties.maxLimit());
		}
		return Math.min(requested, properties.maxLimit());
	}

	private static int count(List<DltRecordResult> results, DltReplayOutcome outcome) {
		return (int) results.stream()
				.filter(result -> result.outcome() == outcome)
				.count();
	}
}
