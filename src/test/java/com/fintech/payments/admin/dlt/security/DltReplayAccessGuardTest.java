package com.fintech.payments.admin.dlt.security;

import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.common.exception.ForbiddenException;
import com.fintech.payments.common.exception.ReplayDisabledException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Защита админского эндпоинта до Spring Security.
 *
 * Проверяем три сценария, которые легко сделать неправильно:
 * kill switch (503), fail fast при пустом токене и отказ на неверный токен,
 * при котором значение секрета не утекает в текст ошибки.
 */
class DltReplayAccessGuardTest {

	private static final String TOKEN = "super-secret-admin-token";

	@Test
	void disabledReplayIsRejectedEvenWithCorrectToken() {
		var guard = new DltReplayAccessGuard(properties(false, TOKEN));

		assertThatThrownBy(() -> guard.verify(TOKEN))
				.isInstanceOf(ReplayDisabledException.class)
				.hasMessageContaining("app.admin.dlt-replay.enabled");
	}

	@Test
	void enabledWithoutTokenFailsAtStartup() {
		// Открытый админ-эндпоинт хуже, чем неподнявшееся приложение.
		assertThatThrownBy(() -> new DltReplayAccessGuard(properties(true, "  ")))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("DLT_REPLAY_TOKEN");
	}

	@Test
	void wrongOrMissingTokenIsForbiddenAndDoesNotLeakSecret() {
		var guard = new DltReplayAccessGuard(properties(true, TOKEN));

		assertThatThrownBy(() -> guard.verify("wrong"))
				.isInstanceOf(ForbiddenException.class)
				.hasMessageNotContaining(TOKEN);
		assertThatThrownBy(() -> guard.verify(null))
				.isInstanceOf(ForbiddenException.class);
	}

	@Test
	void matchingTokenIsAccepted() {
		var guard = new DltReplayAccessGuard(properties(true, TOKEN));

		assertThatCode(() -> guard.verify(TOKEN)).doesNotThrowAnyException();
	}

	private static DltReplayProperties properties(boolean enabled, String token) {
		return new DltReplayProperties(enabled, token, "payments-dlt-replay",
				Duration.ofMillis(50), Duration.ofSeconds(1), 50, 500);
	}
}
