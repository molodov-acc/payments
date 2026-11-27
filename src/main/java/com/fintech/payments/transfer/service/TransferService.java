package com.fintech.payments.transfer.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.payments.common.exception.BadRequestException;
import com.fintech.payments.common.exception.ConflictException;
import com.fintech.payments.common.exception.ResourceNotFoundException;
import com.fintech.payments.idempotency.domain.IdempotencyRecord;
import com.fintech.payments.idempotency.service.IdempotencyService;
import com.fintech.payments.idempotency.service.RequestHasher;
import com.fintech.payments.transfer.domain.Transfer;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.event.TransferInitiatedEvent;
import com.fintech.payments.transfer.mapper.TransferMapper;
import com.fintech.payments.transfer.repository.TransferRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TransferService {

	private final TransferRepository transferRepository;
	private final TransferMapper transferMapper;
	private final IdempotencyService idempotencyService;
	private final ObjectMapper objectMapper;
	private final TransferExecutionService transferExecutionService;
	private final ApplicationEventPublisher eventPublisher;

	/**
	 * Создаёт перевод: блокирует счета, двигает деньги и сохраняет ответ для идемпотентности.
	 * Блокировки берутся до создания перевода, чтобы не читать счета в обход блокировки.
	 */
	@Transactional
	public TransferCreationResult create(String idempotencyKey, CreateTransferRequest request) {
		validateIdempotencyKey(idempotencyKey);
		var requestHash = RequestHasher.sha256(canonicalPayload(request));

		var existing = idempotencyService.findByKey(idempotencyKey);
		if (existing.isPresent()) {
			return replay(existing.get(), requestHash);
		}

		// Счета блокируются до любых чтений в этой транзакции. Если прочитать их сначала
		// обычным findById, в persistence context останется копия со старой @Version,
		// и последующий UPDATE упадёт с ObjectOptimisticLockingFailureException.
		var accounts = transferExecutionService.lockAndValidateAccounts(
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

		// Движение денег в той же транзакции: перевод, балансы и запись идемпотентности
		// коммитятся атомарно. В Шаге 7 вызов переедет в антифрод-консьюмер (после APPROVE).
		transferExecutionService.apply(transfer, accounts);

		// Событие уйдёт в Kafka только после успешного коммита (AFTER_COMMIT):
		// откат БД не должен порождать событие о несуществующем переводе.
		eventPublisher.publishEvent(new TransferInitiatedEvent(
				transfer.getId(),
				transfer.getFromAccountId(),
				transfer.getToAccountId(),
				transfer.getAmount(),
				transfer.getCurrency(),
				Instant.now()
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
