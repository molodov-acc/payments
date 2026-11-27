package com.fintech.payments.common.dto;

import org.springframework.data.domain.Page;

import java.util.List;
import java.util.function.Function;

/**
 * Стабильный контракт пагинации. Наружу не отдаём PageImpl: это внутренняя
 * структура Spring Data, и Boot 3.3+ сам предупреждает, что её сериализация
 * "as-is" не поддерживается. Клиент видит только нужные поля.
 */
public record PageResponse<T>(
		List<T> content,
		int page,
		int size,
		long totalElements,
		int totalPages
) {

	public static <S, T> PageResponse<T> from(Page<S> source, Function<S, T> mapper) {
		return new PageResponse<>(
				source.getContent().stream().map(mapper).toList(),
				source.getNumber(),
				source.getSize(),
				source.getTotalElements(),
				source.getTotalPages()
		);
	}
}
