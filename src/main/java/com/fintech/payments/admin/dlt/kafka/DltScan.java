package com.fintech.payments.admin.dlt.kafka;

import java.util.List;

/**
 * Результат одного сканирования DLT.
 *
 * truncated=true означает, что в DLT остались записи за пределами limit:
 * оператор увидит это в отчёте и сможет повторить вызов с большим лимитом.
 * Молча «дочитать до конца» нельзя — HTTP-запрос синхронный, а DLT может быть большим.
 */
public record DltScan(List<DltRecord> records, boolean truncated) {
}
