package com.fintech.payments.fraud.messaging;

import com.fintech.payments.fraud.service.FraudProcessingService;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class FraudCheckConsumerTest {

	@Mock
	private FraudProcessingService fraudProcessingService;

	@InjectMocks
	private FraudCheckConsumer fraudCheckConsumer;

	@Test
	void delegatesReceivedEventToProcessingService() {
		var event = new TransferInitiatedEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				new BigDecimal("100.00"), "RUB", Instant.now());

		fraudCheckConsumer.onTransferInitiated(event);

		verify(fraudProcessingService).process(event);
	}
}
