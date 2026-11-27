package com.fintech.payments.transfer.event;

import com.fintech.payments.config.KafkaTopicsProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferEventPublisherTest {

	private static final String TOPIC = "transfer.initiated";

	@Mock
	private KafkaTemplate<String, Object> kafkaTemplate;

	private TransferEventPublisher publisher;

	@BeforeEach
	void setUp() {
		publisher = new TransferEventPublisher(kafkaTemplate,
				new KafkaTopicsProperties(TOPIC, TOPIC + ".DLT"));
	}

	@Test
	void sendsEventToConfiguredTopicWithTransferIdAsKey() {
		var event = event();
		when(kafkaTemplate.send(TOPIC, event.transferId().toString(), event))
				.thenReturn(CompletableFuture.completedFuture(null));

		publisher.onTransferInitiated(event);

		verify(kafkaTemplate).send(TOPIC, event.transferId().toString(), event);
	}

	@Test
	void doesNotThrowWhenBrokerRejectsTheSend() {
		var event = event();
		when(kafkaTemplate.send(TOPIC, event.transferId().toString(), event))
				.thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

		assertThatCode(() -> publisher.onTransferInitiated(event)).doesNotThrowAnyException();
	}

	private static TransferInitiatedEvent event() {
		return new TransferInitiatedEvent(
				UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("100.00"), "RUB", Instant.now());
	}
}
