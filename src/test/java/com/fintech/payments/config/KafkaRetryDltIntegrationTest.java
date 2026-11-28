package com.fintech.payments.config;

import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.observability.metrics.PaymentsMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.util.backoff.BackOff;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Сквозная проверка политики ошибок на реальном (встроенном) брокере:
 *   - временный сбой ретраится и после исчерпания повторов уходит в DLT;
 *   - «неретраибельная» ошибка уходит в DLT сразу;
 *   - битый JSON не блокирует партицию: уезжает в DLT, следующие сообщения обрабатываются.
 *
 * Тест не поднимает Spring-контекст: брокер даёт @EmbeddedKafka, а компоненты
 * собираются теми же методами конфигурации, что и в приложении.
 */
@EmbeddedKafka(kraft = true, partitions = 1,
		// Не перезаписываем spring.kafka.bootstrap-servers: иначе адрес погашенного
		// embedded-брокера «протечёт» в следующие Spring-тесты и они будут ждать таймаут.
		bootstrapServersProperty = "test.embedded.kafka.brokers",
		topics = {
				KafkaRetryDltIntegrationTest.RETRY_TOPIC, KafkaRetryDltIntegrationTest.RETRY_DLT_TOPIC,
				KafkaRetryDltIntegrationTest.FATAL_TOPIC, KafkaRetryDltIntegrationTest.FATAL_DLT_TOPIC,
				KafkaRetryDltIntegrationTest.POISON_TOPIC, KafkaRetryDltIntegrationTest.POISON_DLT_TOPIC
		})
class KafkaRetryDltIntegrationTest {

	static final String RETRY_TOPIC = "retry.test.transfer";
	static final String RETRY_DLT_TOPIC = RETRY_TOPIC + ".DLT";
	static final String FATAL_TOPIC = "fatal.test.transfer";
	static final String FATAL_DLT_TOPIC = FATAL_TOPIC + ".DLT";
	static final String POISON_TOPIC = "poison.test.transfer";
	static final String POISON_DLT_TOPIC = POISON_TOPIC + ".DLT";

	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);

	@Test
	void retriesTransientFailuresThenPublishesToDlt(EmbeddedKafkaBroker broker) throws Exception {
		var topics = new KafkaTopicsProperties(RETRY_TOPIC, RETRY_DLT_TOPIC);
		var attempts = new AtomicInteger();
		var json = jsonTemplate(broker);
		var bytes = bytesTemplate(broker);
		var container = startContainer(broker, topics, json, bytes, record -> {
			attempts.incrementAndGet();
			throw new IllegalStateException("database is down");
		});
		try {
			send(json, RETRY_TOPIC, new TestEvent("transfer-1", "payload"));

			var deadLetter = dltRecord(broker, topics);

			// 1 попытка + 3 повтора с паузами 20ms -> 40ms -> 80ms.
			assertThat(attempts).hasValue(4);
			assertThat(deadLetter.value()).isNotNull();
			assertThat(textHeader(deadLetter, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(RETRY_TOPIC);
			assertThat(deadLetter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_FQCN)).isNotNull();
		}
		finally {
			container.stop();
		}
	}

	@Test
	void sendsNotRetryableFailureToDltWithoutRetries(EmbeddedKafkaBroker broker) throws Exception {
		var topics = new KafkaTopicsProperties(FATAL_TOPIC, FATAL_DLT_TOPIC);
		var attempts = new AtomicInteger();
		var json = jsonTemplate(broker);
		var bytes = bytesTemplate(broker);
		var container = startContainer(broker, topics, json, bytes, record -> {
			attempts.incrementAndGet();
			throw new ResourceNotFoundException("Transfer not found");
		});
		try {
			send(json, FATAL_TOPIC, new TestEvent("transfer-2", "payload"));

			var deadLetter = dltRecord(broker, topics);

			assertThat(attempts).hasValue(1);
			assertThat(textHeader(deadLetter, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(FATAL_TOPIC);
		}
		finally {
			container.stop();
		}
	}

	@Test
	void routesUndeserializableRecordToDltAndKeepsConsuming(EmbeddedKafkaBroker broker) throws Exception {
		var topics = new KafkaTopicsProperties(POISON_TOPIC, POISON_DLT_TOPIC);
		var attempts = new AtomicInteger();
		var json = jsonTemplate(broker);
		var bytes = bytesTemplate(broker);
		var container = startContainer(broker, topics, json, bytes, record -> attempts.incrementAndGet());
		try {
			var raw = "not-a-json".getBytes(StandardCharsets.UTF_8);
			bytes.send(POISON_TOPIC, "broken", raw).get(SEND_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

			var deadLetter = dltRecord(broker, topics);

			// В DLT уехали ровно те байты, что пришли в топик: payload не потерян.
			assertThat(deadLetter.value()).containsExactly(raw);
			assertThat(deadLetter.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_FQCN)).isNotNull();
			assertThat(attempts).hasValue(0);

			// Следующее сообщение в той же партиции обрабатывается: offset сдвинулся,
			// «ядовитая пилюля» не заблокировала партицию.
			send(json, POISON_TOPIC, new TestEvent("transfer-3", "payload"));
			await().atMost(TIMEOUT).untilAsserted(() -> assertThat(attempts).hasValue(1));
		}
		finally {
			container.stop();
		}
	}

	private static ConcurrentMessageListenerContainer<String, TestEvent> startContainer(
			EmbeddedKafkaBroker broker,
			KafkaTopicsProperties topics,
			KafkaTemplate<String, Object> jsonTemplate,
			KafkaTemplate<String, byte[]> bytesTemplate,
			MessageListener<String, TestEvent> listener) {

		var consumerFactory = new DefaultKafkaConsumerFactory<String, TestEvent>(
				consumerProps(broker, "retry-dlt-" + UUID.randomUUID()),
				new StringDeserializer(),
				new ErrorHandlingDeserializer<>(new JsonDeserializer<>(TestEvent.class, false)));

		var containerProperties = new ContainerProperties(topics.transferInitiated());
		containerProperties.setAckMode(ContainerProperties.AckMode.RECORD);

		var container = new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);
		container.setupMessageListener(listener);
		container.setCommonErrorHandler(errorHandler(topics, jsonTemplate, bytesTemplate));
		container.start();
		return container;
	}

	private static CommonErrorHandler errorHandler(KafkaTopicsProperties topics,
												   KafkaTemplate<String, Object> jsonTemplate,
												   KafkaTemplate<String, byte[]> bytesTemplate) {
		var config = new KafkaErrorHandlingConfig();
		// Паузы короче продакшн-значений, чтобы тест не ждал 7 секунд.
		BackOff backOff = config.kafkaRetryBackOff(
				new KafkaRetryProperties(3, Duration.ofMillis(20), 2.0));
		return config.kafkaCommonErrorHandler(
				config.deadLetterPublishingRecoverer(jsonTemplate, bytesTemplate, topics),
				backOff,
				new PaymentsMetrics(new SimpleMeterRegistry()));
	}

	private static KafkaTemplate<String, Object> jsonTemplate(EmbeddedKafkaBroker broker) {
		var producerFactory = new DefaultKafkaProducerFactory<String, Object>(
				KafkaTestUtils.producerProps(broker), new StringSerializer(), new JsonSerializer<>());
		return new KafkaTemplate<>(producerFactory);
	}

	private static KafkaTemplate<String, byte[]> bytesTemplate(EmbeddedKafkaBroker broker) {
		var producerFactory = new DefaultKafkaProducerFactory<String, byte[]>(
				KafkaTestUtils.producerProps(broker), new StringSerializer(), new ByteArraySerializer());
		return new KafkaTemplate<>(producerFactory);
	}

	private static Map<String, Object> consumerProps(EmbeddedKafkaBroker broker, String group) {
		return KafkaTestUtils.consumerProps(broker.getBrokersAsString(), group, "false");
	}

	private static void send(KafkaTemplate<String, Object> template, String topic, TestEvent event)
			throws Exception {
		template.send(topic, event.id(), event).get(SEND_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
	}

	private static ConsumerRecord<String, byte[]> dltRecord(EmbeddedKafkaBroker broker,
															KafkaTopicsProperties topics) {
		var consumerFactory = new DefaultKafkaConsumerFactory<String, byte[]>(
				consumerProps(broker, "dlt-reader-" + UUID.randomUUID()),
				new StringDeserializer(),
				new ByteArrayDeserializer());
		try (var consumer = consumerFactory.createConsumer()) {
			consumer.subscribe(List.of(topics.transferInitiatedDlt()));
			return KafkaTestUtils.getSingleRecord(consumer, topics.transferInitiatedDlt(), TIMEOUT);
		}
	}

	private static String textHeader(ConsumerRecord<?, ?> record, String name) {
		var header = record.headers().lastHeader(name);
		return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
	}

	public record TestEvent(String id, String payload) {
	}
}
