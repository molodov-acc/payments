package com.fintech.payments.transfer.api;

import com.fintech.payments.common.dto.PageResponse;
import com.fintech.payments.transfer.domain.TransferStatus;
import com.fintech.payments.transfer.dto.CreateTransferRequest;
import com.fintech.payments.transfer.dto.TransferResponse;
import com.fintech.payments.transfer.service.TransferFacade;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/transfers")
@RequiredArgsConstructor
public class TransferController {

	private final TransferFacade transferFacade;

	@PostMapping
	public ResponseEntity<TransferResponse> create(
			@RequestHeader("Idempotency-Key") String idempotencyKey,
			@Valid @RequestBody CreateTransferRequest request) {

		var result = transferFacade.create(idempotencyKey, request);
		var httpStatus = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
		var location = ServletUriComponentsBuilder.fromCurrentRequest()
				.path("/{id}")
				.buildAndExpand(result.response().id())
				.toUri();
		return ResponseEntity.status(httpStatus).location(location).body(result.response());
	}

	@GetMapping
	public PageResponse<TransferResponse> list(
			@RequestParam(required = false) TransferStatus status,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return transferFacade.list(status, page, size);
	}

	@GetMapping("/{id}")
	public TransferResponse getById(@PathVariable UUID id) {
		return transferFacade.getById(id);
	}
}
