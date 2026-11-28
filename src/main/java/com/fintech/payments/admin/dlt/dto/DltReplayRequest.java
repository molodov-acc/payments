package com.fintech.payments.admin.dlt.dto;

import jakarta.validation.constraints.Min;

/**
 * Параметры replay. Оба поля необязательные:
 *   limit  — сколько записей обработать (null = default-limit из конфигурации);
 *   dryRun — null трактуется как true: по умолчанию оператор только смотрит отчёт.
 *
 * Boolean/Integer вместо примитивов: с примитивами отсутствующее поле приходило бы
 * нулём/false, и «не указал dryRun» превращалось бы в «переигрывай всё» — опасный дефолт.
 *
 * @Min срабатывает только на не-null значении; верхнюю границу проверяет сервис
 * (max-limit из конфигурации), чтобы не дублировать число в аннотации и в yaml.
 */
public record DltReplayRequest(
		@Min(value = 1, message = "must be greater than 0")
		Integer limit,
		Boolean dryRun
) {
}
