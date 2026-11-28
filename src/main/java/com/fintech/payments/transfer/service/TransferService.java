package com.fintech.payments.transfer.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.common.dto.PageResponse;
import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.config.KafkaTopicsProperties;
import com.fintech.payments.idempotency.domain.IdempotencyRecord;
import com.fintech.payments.idempotency.service.IdempotencyService;
import com.fintech.payments.idempotency.service.RequestHasher;
import com.fintech.payments.outbox.dto.OutboxEvent;
import com.fintech.payments.outbox.service.OutboxWriter;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.mapper.TransferMapper;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TransferService {

	private static final int MAX_PAGE_SIZE = 100;

	private final TransferRepository transferRepository;
	private final TransferMapper transferMapper;
	private final IdempotencyService idempotencyService;
	private final ObjectMapper objectMapper;
	private final TransferExecutionService transferExecutionService;
	private final OutboxWriter outboxWriter;
	private final KafkaTopicsProperties topics;

	/**
	 * Создаёт перевод и ставит событие в outbox для антифрод-проверки.
	 * Деньги на этом шаге НЕ двигаются: списание/зачисление выполнит
	 * антифрод-консьюмер после решения APPROVE. Поэтому счета проверяются
	 * без блокировок — актуальность повторно проверяется перед списанием.
	 */
	@Transactional
	public TransferCreationResult create(String idempotencyKey, CreateTransferRequest request) {
		validateIdempotencyKey(idempotencyKey);
		var requestHash = RequestHasher.sha256(canonicalPayload(request));

		var existing = idempotencyService.findByKey(idempotencyKey);
		if (existing.isPresent()) {
			return replay(existing.get(), requestHash);
		}

		var accounts = transferExecutionService.validateAccounts(
				request.fromAccountId(), request.toAccountId());

		var amount = request.amount().setScale(2, RoundingMode.UNNECESSARY);
		var transfer = Transfer.initiate(
				accounts.source().getId(),
				accounts.target().getId(),
				amount,
				accounts.source().getCurrency(),
				normalizeDescription(request.description())
		);
		transferRepository.save(transfer);

		// Событие пишется в outbox в ТОЙ ЖЕ транзакции, что и перевод:
		// либо закоммичены и перевод, и событие, либо ничего. Падение процесса
		// после коммита больше не теряет событие — его отправит outbox-relay.
		outboxWriter.append(new OutboxEvent(
				TransferInitiatedEvent.EVENT_TYPE,
				topics.transferInitiated(),
				transfer.getId().toString(),
				transfer.getId(),
				new TransferInitiatedEvent(
						transfer.getId(),
						transfer.getFromAccountId(),
						transfer.getToAccountId(),
						transfer.getAmount(),
						transfer.getCurrency(),
						transfer.getCreatedAt()
				)
		));

		var response = transferMapper.toResponse(transfer);
		// Ключ идемпотентности пишется в той же транзакции, что и перевод:
		// либо есть и перевод, и ключ, либо нет ничего.
		idempotencyService.storeCompleted(
				idempotencyKey,
				requestHash,
				HttpStatus.CREATED.value(),
				serialize(response),
				transfer.getId()
		);
		return new TransferCreationResult(response, false);
	}

	@Transactional(readOnly = true)
	public TransferResponse getById(UUID id) {
		return transferRepository.findById(id)
				.map(transferMapper::toResponse)
				.orElseThrow(() -> new ResourceNotFoundException("Transfer %s not found".formatted(id)));
	}

	/**
	 * Список/очередь переводов. FIFO по createdAt: старые заявки разбираются
	 * первыми, id — стабильный tie-breaker для пагинации. Фильтр по статусу
	 * опционален. Покрывается индексом idx_transfers_status_created.
	 */
	@Transactional(readOnly = true)
	public PageResponse<TransferResponse> search(TransferStatus status, int page, int size) {
		validatePageRequest(page, size);
		var pageable = PageRequest.of(page, size, Sort.by(
				Sort.Order.asc("createdAt"),
				Sort.Order.asc("id")));

		var result = status == null
				? transferRepository.findAll(pageable)
				: transferRepository.findByStatus(status, pageable);
		return PageResponse.from(result, transferMapper::toResponse);
	}

	/**
	 * Без этого guard'а page=-1 или size=0 уходят в PageRequest.of,
	 * который кидает IllegalArgumentException -> клиент получает 500.
	 * Явная проверка возвращает 400 ProblemDetail.
	 */
	private static void validatePageRequest(int page, int size) {
		if (page < 0) {
			throw new BadRequestException("page must be greater than or equal to 0");
		}
		if (size < 1 || size > MAX_PAGE_SIZE) {
			throw new BadRequestException("size must be between 1 and %d".formatted(MAX_PAGE_SIZE));
		}
	}

	private TransferCreationResult replay(IdempotencyRecord record, String requestHash) {
		if (!record.getRequestHash().equals(requestHash)) {
			throw new ConflictException(
					"Idempotency-Key '%s' was already used with a different request".formatted(record.getRequestKey()));
		}
		return new TransferCreationResult(deserialize(record.getResponseBody()), true);
	}

	private static String canonicalPayload(CreateTransferRequest request) {
		var amount = request.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString();
		return "%s|%s|%s|%s".formatted(
				request.fromAccountId(),
				request.toAccountId(),
				amount,
				Objects.requireNonNullElse(request.description(), "").trim()
		);
	}

	private static void validateIdempotencyKey(String idempotencyKey) {
		if (idempotencyKey == null || idempotencyKey.isBlank()
				|| idempotencyKey.length() < 8 || idempotencyKey.length() > 64) {
			throw new BadRequestException("Idempotency-Key must be between 8 and 64 characters long");
		}
	}

	private static String normalizeDescription(String description) {
		if (description == null) {
			return null;
		}
		var trimmed = description.trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	private String serialize(TransferResponse response) {
		try {
			return objectMapper.writeValueAsString(response);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException("Cannot serialize idempotency response", ex);
		}
	}

	private TransferResponse deserialize(String body) {
		try {
			return objectMapper.readValue(body, TransferResponse.class);
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException("Cannot deserialize idempotency response", ex);
		}
	}
}
