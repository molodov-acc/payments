package com.fintech.payments.outbox.relay;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Включает планировщик и регистрирует {@link OutboxProperties}.
 *
 * @EnableScheduling здесь, а не на главном классе: расписание — деталь outbox-среза.
 * Boot по умолчанию создаёт однопоточный ThreadPoolTaskScheduler, поэтому тики
 * relay и cleanup не накладываются друг на друга. Релей и не требует параллельности:
 * батч читается с FOR UPDATE SKIP LOCKED, так что масштабируются количеством инстансов,
 * а не потоков внутри одного процесса.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxConfig {
}
