package com.fintech.payments.fraud.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Пороги антифрод-правил. Вынесены в конфигурацию, чтобы правила менялись
 * без перекомпиляции: yaml -> переменные окружения -> конфиг-сервер.
 *
 * Пороги velocity — максимально допустимое число переводов в окне, включая текущий:
 * count > review — на ручной разбор, count > reject — отклонение.
 */
@Validated
@ConfigurationProperties(prefix = "app.fraud")
public record FraudRuleProperties(
		@NotNull Duration velocityWindow,
		@PositiveOrZero int velocityReviewThreshold,
		@PositiveOrZero int velocityRejectThreshold,
		@NotNull @DecimalMin("0.00") BigDecimal reviewAmountThreshold,
		@NotNull @DecimalMin("0.00") BigDecimal rejectAmountThreshold
) {

	@AssertTrue(message = "velocity-review-threshold must be lower than velocity-reject-threshold")
	public boolean isVelocityThresholdsOrdered() {
		return velocityReviewThreshold < velocityRejectThreshold;
	}

	@AssertTrue(message = "review-amount-threshold must be lower than reject-amount-threshold")
	public boolean isAmountThresholdsOrdered() {
		return reviewAmountThreshold.compareTo(rejectAmountThreshold) < 0;
	}
}
