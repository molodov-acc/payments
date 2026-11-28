package com.fintech.payments;

import com.fintech.payments.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

/**
 * Smoke-тест контекста. Живёт в интеграционной фазе, а не в юнит-фазе:
 * приложению нужны Postgres и Kafka, поэтому без Testcontainers оно не поднимется.
 * Контекст тот же, что у остальных IT-классов, так что лишнего старта не будет.
 */
class ApplicationContextIT extends AbstractIntegrationTest {

	@Test
	void contextLoads() {
	}
}
