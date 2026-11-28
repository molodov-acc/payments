package com.fintech.payments.admin.dlt.api;

import com.fintech.payments.admin.dlt.domain.DltReplayOutcome;
import com.fintech.payments.admin.dlt.dto.DltRecordResult;
import com.fintech.payments.admin.dlt.dto.DltReplayRequest;
import com.fintech.payments.admin.dlt.dto.DltReplayResponse;
import com.fintech.payments.admin.dlt.security.DltReplayAccessGuard;
import com.fintech.payments.admin.dlt.service.DltReplayService;
import com.fintech.payments.common.exception.ForbiddenException;
import com.fintech.payments.common.exception.ReplayDisabledException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static com.fintech.payments.support.ProblemAssertions.expectProblem;
import static com.fintech.payments.support.ProblemAssertions.expectValidationError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-контракт админского replay: токен проверяется ДО сервиса, тело необязательное,
 * ошибки приходят в том же ProblemDetail-формате, что и у остального API.
 *
 * Сервис и guard замоканы: реальное чтение DLT проверяется в DltReplayIT,
 * а сравнение токенов — в DltReplayAccessGuardTest.
 */
@WebMvcTest(DltReplayController.class)
class DltReplayControllerTest {

	private static final String TOKEN_HEADER = "X-Admin-Token";
	private static final String TOKEN = "admin-token";

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private DltReplayService dltReplayService;

	@MockitoBean
	private DltReplayAccessGuard accessGuard;

	@Test
	void emptyBodyUsesSafeDefaultsAndReturnsReport() throws Exception {
		when(dltReplayService.replay(any())).thenReturn(new DltReplayResponse(true, 2, 0, 1, 1, 0, false,
				List.of(new DltRecordResult(0, 5, "key-1", DltReplayOutcome.WOULD_REPLAY,
						"transfer.initiated", null))));

		mockMvc.perform(post("/api/v1/admin/dlt/replay").header(TOKEN_HEADER, TOKEN))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.dryRun").value(true))
				.andExpect(jsonPath("$.scanned").value(2))
				.andExpect(jsonPath("$.wouldReplay").value(1))
				.andExpect(jsonPath("$.records[0].outcome").value("WOULD_REPLAY"))
				.andExpect(jsonPath("$.records[0].partition").value(0))
				.andExpect(jsonPath("$.records[0].offset").value(5));

		// Отсутствующее тело -> null-поля, а не dryRun=false/limit=0.
		var captor = ArgumentCaptor.forClass(DltReplayRequest.class);
		verify(dltReplayService).replay(captor.capture());
		assertThat(captor.getValue().dryRun()).isNull();
		assertThat(captor.getValue().limit()).isNull();
		verify(accessGuard).verify(TOKEN);
	}

	@Test
	void missingTokenHeaderIsBadRequestAndServiceIsNotCalled() throws Exception {
		expectProblem(mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{}")),
				HttpStatus.BAD_REQUEST, "bad-request", "Missing request header")
				.andExpect(jsonPath("$.detail").value("Required header 'X-Admin-Token' is missing"));

		verifyNoInteractions(dltReplayService);
	}

	@Test
	void invalidTokenIsForbiddenAndServiceIsNotCalled() throws Exception {
		doThrow(new ForbiddenException("Invalid X-Admin-Token"))
				.when(accessGuard).verify("wrong");

		expectProblem(mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.header(TOKEN_HEADER, "wrong")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"dryRun\":true}")),
				HttpStatus.FORBIDDEN, "forbidden", "Forbidden");

		verifyNoInteractions(dltReplayService);
	}

	@Test
	void disabledReplayIsServiceUnavailable() throws Exception {
		doThrow(new ReplayDisabledException("DLT replay is disabled"))
				.when(accessGuard).verify(anyString());

		expectProblem(mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.header(TOKEN_HEADER, TOKEN)),
				HttpStatus.SERVICE_UNAVAILABLE, "replay-disabled", "Replay disabled");

		verifyNoInteractions(dltReplayService);
	}

	@Test
	void zeroLimitIsValidationError() throws Exception {
		expectValidationError(mockMvc.perform(post("/api/v1/admin/dlt/replay")
						.header(TOKEN_HEADER, TOKEN)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"limit\":0}")),
				"limit");

		verifyNoInteractions(dltReplayService);
	}
}
