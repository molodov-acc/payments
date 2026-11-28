package com.fintech.payments.config;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.BackOff;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Политика обработки ошибок консьюмеров: retry с экспоненциальной паузой и DLT.
 *
 * Как это работает:
 *   1) слушатель падает с исключением;
 *   2) DefaultErrorHandler откатывает offset (seek) и ждёт по BackOff;
 *   3) после исчерпания повторов вызывает DeadLetterPublishingRecoverer;
 *   4) recoverer публикует запись в transfer.initiated.DLT и возвращает управление;
 *   5) только после успешной публикации offset коммитится — сообщение не потеряно.
 *
 * Бин CommonErrorHandler подхватывается Spring Boot автоматически
 * (KafkaAnnotationDrivenConfiguration -> commonErrorHandler.getIfUnique()),
 * поэтому @KafkaListener-контейнеры используют эту политику без дополнительных настроек.
 */
@Configuration
@EnableConfigurationProperties(KafkaRetryProperties.class)
public class KafkaErrorHandlingConfig {

	/**
	 * Имя бина BackOff. Нужно для явного @Qualifier: в контексте могут появиться
	 * другие BackOff (например, для RetryTemplate), и подстановка «по типу» станет неоднозначной.
	 */
	public static final String RETRY_BACK_OFF_BEAN = "kafkaRetryBackOff";

	/**
	 * Имя шаблона для «сырых» байтов. Обычный JSON-шаблон не подходит: битый payload
	 * нельзя распарсить, его нужно переслать в DLT как есть.
	 */
	public static final String DLT_BYTES_TEMPLATE_BEAN = "dltBytesTemplate";

	/**
	 * Экспоненциальный backoff. Фиксированный FixedBackOff здесь не подойдёт:
	 * он даёт одинаковую паузу, а не 1s -> 2s -> 4s.
	 */
	@Bean(RETRY_BACK_OFF_BEAN)
	public BackOff kafkaRetryBackOff(KafkaRetryProperties properties) {
		var backOff = new ExponentialBackOffWithMaxRetries(properties.maxRetries());
		backOff.setInitialInterval(properties.initialInterval().toMillis());
		backOff.setMultiplier(properties.multiplier());
		return backOff;
	}

	@Bean
	public CommonErrorHandler kafkaCommonErrorHandler(
			DeadLetterPublishingRecoverer recoverer,
			@Qualifier(RETRY_BACK_OFF_BEAN) BackOff backOff,
			PaymentsMetrics metrics) {

		// Метрика DLT инкрементится после успешной публикации копии (см. декоратор),
		// а не после исчерпания повторов — иначе счётчик врал бы при сбое самого DLT.
		var meteredRecoverer = new MetricsRecordingRecoverer(recoverer, metrics);
		var handler = new DefaultErrorHandler(meteredRecoverer, backOff);
		// Повторять «перевод не найден» бессмысленно: за 7 секунд он не появится.
		// Такие ошибки уходят в DLT сразу, без пауз.
		handler.addNotRetryableExceptions(ResourceNotFoundException.class);
		return handler;
	}

	/**
	 * Recoverer с двумя шаблонами:
	 *   - byte[] — для ошибок десериализации: ErrorHandlingDeserializer кладёт исходные
	 *     байты в DeserializationException, recoverer восстанавливает их как value,
	 *     и в DLT уезжает ровно то, что пришло в топик;
	 *   - Object — для бизнес-ошибок: событие уже десериализовано, публикуем JSON.
	 *
	 * Порядок ключей важен: recoverer берёт первый класс, совместимый по isAssignableFrom,
	 * а Object совместим с чем угодно — поэтому byte[] должен идти раньше.
	 */
	@Bean
	public DeadLetterPublishingRecoverer deadLetterPublishingRecoverer(
			@Qualifier("kafkaTemplate") KafkaTemplate<String, Object> kafkaTemplate,
			@Qualifier(DLT_BYTES_TEMPLATE_BEAN) KafkaTemplate<String, byte[]> dltBytesTemplate,
			KafkaTopicsProperties topics) {

		Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
		templates.put(byte[].class, dltBytesTemplate);
		templates.put(Object.class, kafkaTemplate);

		return new DeadLetterPublishingRecoverer(
				templates,
				new DltDestinationResolver(topics.transferInitiatedDlt()));
	}

	/**
	 * Продюсер для DLT-копий с нераспознанным payload. Остальные настройки
	 * (acks=all, idempotence) берутся из spring.kafka.producer.*, а адрес брокера —
	 * из KafkaConnectionDetails: иначе в интеграционных тестах DLT-копии уезжали бы
	 * в локальный compose, пока консьюмер слушает контейнер.
	 */
	@Bean(DLT_BYTES_TEMPLATE_BEAN)
	public KafkaTemplate<String, byte[]> dltBytesTemplate(KafkaProperties kafkaProperties,
														  KafkaConnectionDetails connectionDetails) {
		var producerFactory = new DefaultKafkaProducerFactory<>(
				KafkaProducerSupport.producerProperties(kafkaProperties, connectionDetails),
				new StringSerializer(),
				new ByteArraySerializer());
		return new KafkaTemplate<>(producerFactory);
	}
}
