package com.fintech.payments.review.repository;

import com.fintech.payments.review.domain.TransferReview;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/**
 * Аудит ревью — только INSERT: update/delete-сценариев у таблицы нет.
 * Защита от повторного решения — блокировка строки перевода и guard
 * по статусу в TransferReviewService; UNIQUE(transfer_id) в БД остаётся
 * вторым рубежом.
 */
public interface TransferReviewRepository extends JpaRepository<TransferReview, UUID> {
}
