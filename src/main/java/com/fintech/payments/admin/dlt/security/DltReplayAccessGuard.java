package com.fintech.payments.admin.dlt.security;

import com.fintech.payments.admin.dlt.config.DltReplayProperties;
import com.fintech.payments.common.exception.ForbiddenException;
import com.fintech.payments.common.exception.ReplayDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Проверка доступа к админскому эндпоинту replay до появления Spring Security.
 *
 * Что здесь важно:
 *   - fail fast на старте: enabled=true и пустой токен — это открытый админ-эндпоинт,
 *     поэтому приложение лучше не поднять, чем поднять с дырой;
 *   - сравнение через MessageDigest.isEqual (constant-time на равной длине) —
 *     обычный equals() позволяет по времени ответа подбирать токен побайтово;
 *   - само значение токена не попадает ни в лог, ни в ProblemDetail.
 *
 * Ограничение, которое надо помнить: общий секрет — это заглушка. В проде такой
 * эндпоинт закрывают mTLS/сетевой политикой, а identity берут из SecurityContext.
 */
@Slf4j
@Component
public class DltReplayAccessGuard {

	private final boolean enabled;
	private final byte[] expectedToken;

	public DltReplayAccessGuard(DltReplayProperties properties) {
		this.enabled = properties.enabled();
		var token = properties.token() == null ? "" : properties.token();
		if (enabled && token.isBlank()) {
			throw new IllegalStateException(
					"app.admin.dlt-replay.enabled=true, но токен не задан: задайте DLT_REPLAY_TOKEN");
		}
		this.expectedToken = token.getBytes(StandardCharsets.UTF_8);
	}

	public void verify(String providedToken) {
		if (!enabled) {
			throw new ReplayDisabledException(
					"DLT replay is disabled: set app.admin.dlt-replay.enabled=true");
		}
		var provided = providedToken == null ? new byte[0] : providedToken.getBytes(StandardCharsets.UTF_8);
		if (!MessageDigest.isEqual(expectedToken, provided)) {
			log.warn("Rejected DLT replay attempt: invalid X-Admin-Token");
			throw new ForbiddenException("Invalid X-Admin-Token");
		}
	}
}
