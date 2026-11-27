package com.fintech.payments.config;

import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.SerializationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.serializer.SerializationUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Проверяет выбор шаблона публикации в DLT: «сырые» байты для сломанной десериализации
 * и JSON для бизнес-ошибок. Именно здесь легко перепутать порядок ключей в Map:
 * Object совместим с byte[], поэтому byte[] должен проверяться первым.
 */
@ExtendWith(MockitoExtension.class)
class DeadLetterPublishingRecovererTest {

	private static final String TOPIC = "transfer.initiated";
	private static final String DLT_TOPIC = "transfer.initiated.DLT";

	@Mock
	private KafkaTemplate<String, Object> jsonTemplate;

	@Mock
	private KafkaTemplate<String, byte[]> bytesTemplate;

	private DeadLetterPublishingRecoverer recoverer;

	@BeforeEach
	void setUp() {
		recoverer = new KafkaErrorHandlingConfig().deadLetterPublishingRecoverer(
				jsonTemplate, bytesTemplate, new KafkaTopicsProperties(TOPIC, DLT_TOPIC));
	}

	@Test
	@SuppressWarnings("unchecked")
	void publishesDeserializationFailureAsOriginalBytes() throws Exception {
		var raw = "not-a-json".getBytes(StandardCharsets.UTF_8);
		var record = new ConsumerRecord<String, Object>(TOPIC, 2, 42L, "transfer-1", null);
		// ErrorHandlingDeserializer кладёт исходные байты в DeserializationException-заголовок,
		// а value оставляет null — recoverer восстанавливает payload из заголовка.
		SerializationUtils.deserializationException(
				record.headers(), raw, new SerializationException("bad json"), false);
		when(bytesTemplate.send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
				.thenReturn(CompletableFuture.completedFuture(null));
		ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);

		recoverer.accept(record, new SerializationException("bad json"));

		verify(bytesTemplate).send(captor.capture());
		verify(jsonTemplate, never()).send(ArgumentMatchers.<ProducerRecord<String, Object>>any());

		ProducerRecord<?, ?> published = captor.getValue();
		assertThat(published.topic()).isEqualTo(DLT_TOPIC);
		assertThat(published.partition()).isNull();
		assertThat(published.key()).isEqualTo("transfer-1");
		assertThat((byte[]) published.value()).containsExactly(raw);
		assertThat(textHeader(published, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(TOPIC);
		assertThat(published.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_FQCN)).isNotNull();
	}

	@Test
	@SuppressWarnings("unchecked")
	void publishesBusinessFailureAsJsonEvent() throws Exception {
		var event = event();
		var record = new ConsumerRecord<String, Object>(
				TOPIC, 1, 7L, event.transferId().toString(), event);
		when(jsonTemplate.send(ArgumentMatchers.<ProducerRecord<String, Object>>any()))
				.thenReturn(CompletableFuture.completedFuture(null));
		ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);

		recoverer.accept(record, new IllegalStateException("database is down"));

		verify(jsonTemplate).send(captor.capture());
		verify(bytesTemplate, never()).send(ArgumentMatchers.<ProducerRecord<String, byte[]>>any());

		ProducerRecord<?, ?> published = captor.getValue();
		assertThat(published.topic()).isEqualTo(DLT_TOPIC);
		assertThat(published.value()).isSameAs(event);
		assertThat(textHeader(published, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(TOPIC);
		assertThat(textHeader(published, KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isEqualTo("database is down");
	}

	private static String textHeader(ProducerRecord<?, ?> record, String name) {
		var header = record.headers().lastHeader(name);
		return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
	}

	private static TransferInitiatedEvent event() {
		return new TransferInitiatedEvent(
				UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("100.00"), "RUB", Instant.now());
	}
}
