package com.fintech.payments.admin.dlt.api;

import com.fintech.payments.admin.dlt.dto.DltReplayRequest;
import com.fintech.payments.admin.dlt.dto.DltReplayResponse;
import com.fintech.payments.admin.dlt.security.DltReplayAccessGuard;
import com.fintech.payments.admin.dlt.service.DltReplayService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Операторский replay ядовитых сообщений из transfer.initiated.DLT.
 *
 * POST, а не GET: операция меняет состояние (публикует сообщения в Kafka),
 * и её нельзя случайно выполнить из адресной строки или префетчером браузера.
 *
 * Тело запроса необязательное: без него работает дефолт (dryRun=true, limit из конфигурации),
 * поэтому curl сводится к одной строке.
 *
 * Пока нет Spring Security, доступ закрыт общим секретом X-Admin-Token
 * (см. DltReplayAccessGuard). Когда появится security, проверку заменит
 * SecurityContext + роль ADMIN, а контракт эндпоинта не изменится.
 */
@RestController
@RequestMapping("/api/v1/admin/dlt")
@RequiredArgsConstructor
public class DltReplayController {

	static final String ADMIN_TOKEN_HEADER = "X-Admin-Token";

	private final DltReplayService dltReplayService;
	private final DltReplayAccessGuard accessGuard;

	@PostMapping("/replay")
	public DltReplayResponse replay(
			@RequestHeader(ADMIN_TOKEN_HEADER) String adminToken,
			@Valid @RequestBody(required = false) DltReplayRequest request) {

		// Проверка токена — до сервиса: без неё нельзя даже читать DLT.
		accessGuard.verify(adminToken);
		return dltReplayService.replay(request == null ? new DltReplayRequest(null, null) : request);
	}
}
