package com.fintech.payments.transfer.service;

import com.fintech.payments.transfer.dto.TransferResponse;

/**
 * Результат создания перевода. replayed = true означает, что ответ взят
 * из сохранённой записи идемпотентности (повторный запрос с тем же ключом).
 */
public record TransferCreationResult(TransferResponse response, boolean replayed) {
}
