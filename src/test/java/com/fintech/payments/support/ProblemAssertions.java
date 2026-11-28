package com.fintech.payments.support;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Проверки единого формата ошибок (RFC 7807), чтобы в каждом негативном тесте
 * не повторять пять одинаковых andExpect.
 *
 * Проверяем весь контракт, а не только код ответа:
 *   - status;
 *   - Content-Type application/problem+json;
 *   - стабильный type (по нему клиент различает ошибки программно);
 *   - title и наличие timestamp.
 */
public final class ProblemAssertions {

	private static final String TYPE_PREFIX = "https://api.payments.local/errors/";

	private ProblemAssertions() {
	}

	public static ResultActions expectProblem(ResultActions actions, HttpStatus status, String type, String title)
			throws Exception {
		return actions
				.andExpect(status().is(status.value()))
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.status").value(status.value()))
				.andExpect(jsonPath("$.type").value(TYPE_PREFIX + type))
				.andExpect(jsonPath("$.title").value(title))
				.andExpect(jsonPath("$.timestamp").exists());
	}

	/**
	 * Ошибка Bean Validation: поля из errors должны присутствовать по именам,
	 * а не просто "где-то в тексте ответа".
	 */
	public static ResultActions expectValidationError(ResultActions actions, String... fields) throws Exception {
		var result = expectProblem(actions, HttpStatus.BAD_REQUEST, "validation", "Validation failed");
		for (var field : fields) {
			result = result.andExpect(jsonPath("$.errors." + field).exists());
		}
		return result;
	}
}
