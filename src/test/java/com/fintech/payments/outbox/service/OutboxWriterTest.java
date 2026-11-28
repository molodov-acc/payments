package com.fintech.payments.outbox.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fintech.payments.outbox.domain.OutboxMessage;
import com.fintech.payments.outbox.domain.OutboxStatus;
import com.fintech.payments.outbox.dto.OutboxEvent;
import com.fintech.payments.outbox.repository.OutboxMessageRepository;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * OutboxWriter проверяется без Spring: важно, что в outbox попадает именно
 * сериализованный JSON доменного события и что сбой сериализации не «проглатывается»
 * (иначе транзакция закоммитится без события).
 *
 * Propagation.MANDATORY здесь не проверить: без прокси Spring аннотация не работает.
 * Этот инвариант держится не тестом, а тем, что append() вызывается только изнутри
 * транзакции домена; в IT он дополнительно подтверждён сценарием отката.
 */
@ExtendWith(MockitoExtension.class)
class OutboxWriterTest {

	@Mock
	private OutboxMessageRepository outboxMessageRepository;

	/**
	 * Маппер настроен как в приложении: Instant — ISO-8601 строка, а не число
	 * (Boot отключает WRITE_DATES_AS_TIMESTAMPS). Payload в БД должен совпадать
	 * с тем, что получал консьюмер раньше.
	 */
	private final ObjectMapper objectMapper = JsonMapper.builder()
			.addModule(new JavaTimeModule())
			.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
			.build();

	private OutboxWriter writer;

	@BeforeEach
	void setUp() {
		writer = new OutboxWriter(outboxMessageRepository, objectMapper);
	}

	@Test
	void storesSerializedPayloadWithRoutingMetadata() {
		var transferId = UUID.randomUUID();
		var event = new TransferInitiatedEvent(transferId, UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("100.00"), "RUB", Instant.parse("2026-11-28T10:00:00Z"));

		writer.append(new OutboxEvent(TransferInitiatedEvent.EVENT_TYPE, "transfer.initiated",
				transferId.toString(), transferId, event));

		var captor = ArgumentCaptor.forClass(OutboxMessage.class);
		verify(outboxMessageRepository).save(captor.capture());
		var message = captor.getValue();

		assertThat(message.getStatus()).isEqualTo(OutboxStatus.NEW);
		assertThat(message.getEventType()).isEqualTo("transfer.initiated");
		assertThat(message.getTopic()).isEqualTo("transfer.initiated");
		assertThat(message.getMessageKey()).isEqualTo(transferId.toString());
		assertThat(message.getAggregateId()).isEqualTo(transferId);
		assertThat(message.getPayload())
				.contains("\"transferId\":\"%s\"".formatted(transferId))
				.contains("\"amount\":100.00")
				.contains("\"occurredAt\":\"2026-11-28T10:00:00Z\"");
	}

	@Test
	void failsInsteadOfStoringBrokenPayload() throws Exception {
		var failingMapper = mock(ObjectMapper.class);
		var failingWriter = new OutboxWriter(outboxMessageRepository, failingMapper);
		when(failingMapper.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") {
		});

		assertThatThrownBy(() -> failingWriter.append(
				new OutboxEvent("transfer.initiated", "transfer.initiated", "key", UUID.randomUUID(), new Object())))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("Cannot serialize outbox payload");

		// Ничего не сохранено: исключение откатит транзакцию перевода целиком.
		verifyNoInteractions(outboxMessageRepository);
	}
}
