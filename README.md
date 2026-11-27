# Payment Processing Service

Учебный (pet) проект: сервис банковских переводов с антифрод-проверками.
Демонстрирует enterprise-подход: строгие слои, идемпотентность, пессимистичные блокировки,
асинхронную обработку через Kafka, миграции Liquibase и интеграционные тесты на Testcontainers.

## Стек

| Слой | Технология |
|---|---|
| Язык | Java 21 (records, switch expressions, `var`) |
| Framework | Spring Boot 3.5.x (Web, Data JPA, Validation, Kafka, Actuator) |
| Сборка | Maven (Maven Wrapper) |
| БД | PostgreSQL 16 + Liquibase (`ddl-auto: validate`) |
| Брокер | Apache Kafka 3.9 (KRaft, без ZooKeeper) |
| Маппинг | MapStruct + Lombok |
| Тесты | JUnit 5, Mockito, Testcontainers (Postgres + Kafka) |

## Требования

- JDK 21
- Docker + Docker Compose

## Быстрый старт

```bash
# 1. (опционально) свои креды для локальной БД
cp .env.example .env

# 2. инфраструктура: PostgreSQL, Kafka, Kafka UI
docker compose up -d
docker compose ps

# 3. приложение
./mvnw spring-boot:run

# 4. тесты
./mvnw test
```

Приложение поднимается на `http://localhost:8080`, health — `/actuator/health`.
Схема БД создаётся только Liquibase при старте, Hibernate работает в режиме `validate`.

## Как проходит перевод

1. `POST /api/v1/transfers` с заголовком `Idempotency-Key` создаёт перевод в статусе
   `PENDING` и сохраняет ответ. Деньги на этом шаге **не двигаются**.
2. После коммита транзакции в Kafka уходит `TransferInitiatedEvent` в топик `transfer.initiated`.
3. Консьюмер антифрода (группа `payments-fraud-check`) применяет правила:
   лимит суммы и velocity (число переводов счёта за окно времени).
4. Решение сохраняется в `fraud_checks` — одна строка на перевод (`UNIQUE(transfer_id)`):

| Решение | Статус перевода | Что происходит с деньгами |
|---|---|---|
| `APPROVE` | `COMPLETED` | списание/зачисление под пессимистичными блокировками |
| `MANUAL_REVIEW` | `FRAUD_CHECK` | не двигаются, ждут ручного разбора |
| `REJECT` | `REJECTED` | не двигаются, причина — в `status_reason` |

Если одобренный перевод не удалось исполнить (например, на счёте уже нет денег),
он получает `FAILED`, причина также пишется в `status_reason`.

Повторная доставка события из Kafka безопасна: решение читается из `fraud_checks`,
а исполнение идемпотентно по статусу (`COMPLETED` -> no-op). Повторный
`POST` с тем же `Idempotency-Key` возвращает сохранённый снимок ответа (200);
актуальный статус читается через `GET /api/v1/transfers/{id}`.

## Антифрод-правила

| Правило | Порог по умолчанию | Настройка |
|---|---|---|
| Сумма -> `MANUAL_REVIEW` | `>= 100 000.00` | `FRAUD_REVIEW_AMOUNT` |
| Сумма -> `REJECT` | `>= 1 000 000.00` | `FRAUD_REJECT_AMOUNT` |
| Velocity -> `MANUAL_REVIEW` | `> 5` переводов за `PT5M` | `FRAUD_VELOCITY_REVIEW_THRESHOLD`, `FRAUD_VELOCITY_WINDOW` |
| Velocity -> `REJECT` | `> 10` переводов за `PT5M` | `FRAUD_VELOCITY_REJECT_THRESHOLD`, `FRAUD_VELOCITY_WINDOW` |

Пороги валидируются при старте: `review` должен быть строго меньше `reject`, иначе
приложение не поднимется. Velocity считается по таблице `transfers` в PostgreSQL
(индекс `idx_transfers_from_account_created`), окно — от `created_at` самого перевода,
поэтому решение не зависит от задержки доставки события.

Посмотреть решения:

```bash
docker compose exec postgres psql -U payments -d payments -c \
  "select t.id, t.status, t.status_reason, f.decision, f.reason
     from transfers t left join fraud_checks f on f.transfer_id = t.id
    order by t.created_at desc limit 20;"
```


## Локальная инфраструктура

| Сервис | Адрес | Учётные данные |
|---|---|---|
| PostgreSQL | `localhost:5432` | `payments` / `payments`, БД `payments` |
| Kafka (EXTERNAL listener) | `localhost:9092` | — |
| Kafka (INTERNAL listener) | `kafka:29092` (внутри docker-сети) | — |
| Kafka UI | http://localhost:8090 | — |

Kafka запущена в режиме KRaft: один процесс выполняет роли `broker` и `controller`,
ZooKeeper не используется. Автосоздание топиков отключено — топики создаются приложением явно.

| Топик | Продюсер | Консьюмер |
|---|---|---|
| `transfer.initiated` | `TransferEventPublisher` (после коммита БД) | `FraudCheckConsumer`, группа `payments-fraud-check` |

## Структура пакетов

```
com.fintech.payments
├── config/       инфраструктурные бины (Kafka topics, producer, Jackson)
├── common/       общие исключения и ProblemDetail-хендлер (RFC 7807)
├── account/      счета: api / dto / domain / repository / service
├── transfer/     переводы: api / dto / domain / repository / mapper / service / event
├── idempotency/  защита от повторных запросов (Idempotency-Key)
├── fraud/        антифрод: config / domain / repository / service / messaging
└── ...
```

Каждая фича — вертикальный срез со своими слоями `controller -> service -> repository`.
Entity не покидают сервисный слой: наружу отдаются только DTO (records).

## Миграции

```
src/main/resources/db/changelog/
├── db.changelog-master.yaml   # точка входа
└── changes/                   # по одному файлу на изменение схемы
```

## Документация проекта

Технические заметки, журнал решений и чек-лист шагов ведутся локально в
`PROJECT_NOTES.local.md` и намеренно не коммитятся (см. `.gitignore`).
