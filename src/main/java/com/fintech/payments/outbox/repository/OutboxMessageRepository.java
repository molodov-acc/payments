package com.fintech.payments.outbox.repository;

import com.fintech.payments.outbox.domain.OutboxMessage;
import com.fintech.payments.outbox.domain.OutboxStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface OutboxMessageRepository extends JpaRepository<OutboxMessage, UUID> {

	/**
	 * Батч на публикацию: только NEW и только те, чей backoff уже истёк.
	 *
	 * FOR UPDATE SKIP LOCKED — главный трюк: два инстанса (или поток планировщика
	 * и ручной запуск) не возьмут одну строку; второй просто пропустит заблокированные
	 * строки и заберёт следующие. Без SKIP LOCKED второй ждал бы первого,
	 * а с обычным FOR UPDATE весь релей сериализовался бы.
	 *
	 * Порядок created_at, id — FIFO: события уходят в брокер в том порядке,
	 * в котором были записаны.
	 *
	 * @Transactional обязателен: FOR UPDATE работает только внутри транзакции.
	 */
	@Query(value = """
			select * from outbox_messages
			where status = :status and next_attempt_at <= now()
			order by created_at, id
			limit :limit
			for update skip locked
			""", nativeQuery = true)
	List<OutboxMessage> lockPendingBatchByName(@Param("status") String status, @Param("limit") int limit);

	/**
	 * Обёртка над native-запросом: имя статуса в SQL подставляется из enum'а,
	 * а не литералом — переименование константы не разъедется с запросом.
	 */
	default List<OutboxMessage> lockPendingBatch(int limit) {
		return lockPendingBatchByName(OutboxStatus.NEW.name(), limit);
	}

	/**
	 * Cleanup: удаляет давно опубликованные строки, чтобы таблица не росла вечно.
	 * FAILED не удаляется никогда — это очередь на ручной разбор.
	 */
	@Modifying
	@Query("delete from OutboxMessage m where m.status = :status and m.publishedAt < :publishedBefore")
	int deleteByStatusAndPublishedAtBefore(@Param("status") OutboxStatus status,
			@Param("publishedBefore") Instant publishedBefore);
}
