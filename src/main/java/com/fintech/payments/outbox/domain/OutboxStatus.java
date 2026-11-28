package com.fintech.payments.outbox.domain;

/**
 * Состояние строки outbox.
 *
 * NEW       — событие ждёт публикации. Единственное состояние, которое выбирает relay;
 * PUBLISHED — брокер подтвердил запись (ack), повторять нельзя: иначе получим дубли
 *             сверх неизбежного at-least-once;
 * FAILED    — попытки исчерпаны, строка «припаркована». Автоматика её больше не трогает:
 *             нужно глазами прочитать last_error, починить причину и вернуть строку в NEW.
 */
public enum OutboxStatus {
	NEW,
	PUBLISHED,
	FAILED
}
