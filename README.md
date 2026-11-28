# Payment Processing Service

[![CI](https://github.com/molodov-acc/payments/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/molodov-acc/payments/actions/workflows/ci.yml)

Учебный (pet) проект: сервис банковских переводов с антифрод-проверками.
Демонстрирует enterprise-подход: строгие слои, идемпотентность, пессимистичные блокировки,
асинхронную обработку через Kafka, миграции Liquibase и интеграционные тесты на Testcontainers.

## Содержание

- [Стек](#стек) · [Требования](#требования) · [Быстрый старт](#быстрый-старт)
- [Схема потоков](#схема-потоков) · [API](#api) · [Как проходит перевод](#как-проходит-перевод)
- [Ручной разбор (MANUAL_REVIEW)](#ручной-разбор-manual_review) · [Ошибки, повторы и DLT](#ошибки-повторы-и-dlt) · [Replay DLT](#replay-dlt-админский-endpoint) · [Outbox](#надёжная-публикация-событий-outbox)
- [Метрики](#метрики) · [Health probes](#health-probes) · [Антифрод-правила](#антифрод-правила)
- [Локальная инфраструктура](#локальная-инфраструктура) · [Структура пакетов](#структура-пакетов) · [Миграции](#миграции)
- [Тесты](#тесты) · [CI](#ci) · [Ограничения и что дальше](#ограничения-и-что-дальше)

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

# 4. тесты: юнит-быстро (без Docker), полный прогон — на Testcontainers
./mvnw test        # только unit (*Test), инфраструктура не нужна
./mvnw verify      # unit + интеграционные (*IT) на Postgres/Kafka в контейнерах
```

Приложение поднимается на `http://localhost:8080`, health — `/actuator/health`.
Схема БД создаётся только Liquibase при старте, Hibernate работает в режиме `validate`.

## Схема потоков

Один процесс, но три «потока»: синхронный REST, асинхронная проверка через Kafka и
операторское восстановление из DLT.

**Основной сценарий.** Деньги не двигаются, пока антифрод не вынес решение. Событие
пишется в таблицу outbox в **той же транзакции**, что и перевод, а в Kafka его отправляет
отдельный relay — поэтому падение процесса после коммита событие не теряет.

```mermaid
flowchart LR
    client(["Клиент"])
    operator(["Оператор"])

    subgraph svc["payment-processing-service"]
        ctrl["TransferController<br/>POST /api/v1/transfers"]
        facade["TransferFacade<br/>PENDING + снимок ответа в одной транзакции"]
        relay["OutboxRelay<br/>FOR UPDATE SKIP LOCKED"]
        consumer["FraudCheckConsumer<br/>группа payments-fraud-check"]
        rules["FraudRuleEngine<br/>сумма + velocity"]
        exec["TransferExecutionService<br/>PESSIMISTIC_WRITE, id по возрастанию"]
        replay["DltReplayService<br/>dry-run по умолчанию"]
    end

    db[("PostgreSQL<br/>Liquibase, ddl-auto: validate")]
    topic[["transfer.initiated"]]
    dlt[["transfer.initiated.DLT"]]

    client -->|"1. Idempotency-Key + тело"| ctrl
    ctrl --> facade
    facade -->|"2. перевод + ключ идемпотентности"| db
    facade -->|"3. событие в outbox, та же транзакция"| db
    relay -->|"4. NEW-строки -> Kafka, ключ = transferId"| topic
    relay -->|"5. PUBLISHED или backoff"| db
    topic -->|"6. событие"| consumer
    consumer --> rules
    rules -->|"7. решение и статус"| db
    consumer -->|"APPROVE"| exec
    exec -->|"8. списание и зачисление"| db
    consumer -.->|"ошибка после всех повторов"| dlt
    operator -->|"POST /api/v1/admin/dlt/replay"| replay
    dlt --> replay
    replay -.->|"исходные байты, без kafka_dlt-*"| topic
```

**Статусы перевода.** Финальные статусы (`COMPLETED`, `REJECTED`, `FAILED`) неизменны:
повторная доставка события или повторное исполнение для них — no-op.

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /api/v1/transfers
    PENDING --> COMPLETED: антифрод APPROVE + исполнение
    PENDING --> FRAUD_CHECK: MANUAL_REVIEW
    PENDING --> REJECTED: антифрод REJECT
    PENDING --> FAILED: исполнение не удалось
    FRAUD_CHECK --> COMPLETED: review APPROVE
    FRAUD_CHECK --> REJECTED: review REJECT
    FRAUD_CHECK --> FAILED: review APPROVE, но денег не хватило
    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```

**Сбой обработки.** Ретраи блокирующие: партиция ждёт, пока сообщение не обработается
или не уедет в DLT. Так порядок событий по счёту не нарушается ценой пропускной способности.

```mermaid
flowchart TD
    msg["сообщение из transfer.initiated"] --> handle["FraudCheckConsumer"]
    handle --> ok{"обработчик упал?"}
    ok -->|"нет"| committed["offset закоммичен<br/>партиция идёт дальше"]
    ok -->|"да"| kind{"ошибка временная?"}
    kind -->|"доменная, например «перевод не найден»"| toDlt["сразу в transfer.initiated.DLT"]
    kind -->|"да: таймаут, deadlock, недоступна БД"| backoff["повторы 1s -> 2s -> 4s<br/>партиция стоит"]
    backoff --> success{"успех?"}
    success -->|"да"| committed
    success -->|"нет"| toDlt
    toDlt --> replay["POST /api/v1/admin/dlt/replay"]
    replay -->|"исходные байты, тот же ключ"| msg
```

## API

База: `http://localhost:8080`. Формат — JSON (`Content-Type: application/json`),
деньги — строка с двумя знаками (`"100.00"`), идентификаторы — UUID.

| Метод | Путь | Заголовки | Тело / query | Успех | Ошибки |
|---|---|---|---|---|---|
| `POST` | `/api/v1/accounts` | — | `{ownerName, currency?, initialBalance?}` | `201` + `Location`, `AccountResponse` | `400` |
| `GET` | `/api/v1/accounts/{id}` | — | — | `200`, `AccountResponse` | `400` (не UUID), `404` |
| `POST` | `/api/v1/transfers` | `Idempotency-Key` (8..64) | `{fromAccountId, toAccountId, amount, description?}` | `201` (создан) / `200` (повтор ключа) | `400`, `404` (нет счёта), `409` (ключ занят другим телом), `422` (валюта, одинаковые счета, счёт заблокирован) |
| `GET` | `/api/v1/transfers` | — | `status?`, `page` (>= 0), `size` (1..100) | `200`, `PageResponse<TransferResponse>` | `400` |
| `GET` | `/api/v1/transfers/{id}` | — | — | `200`, `TransferResponse` | `400`, `404` |
| `POST` | `/api/v1/transfers/{id}/review` | `X-Reviewer-Id` (1..100) | `{action: APPROVE\|REJECT, comment?}` | `200`, `TransferResponse` | `400`, `404`, `409` (уже разобран) |
| `POST` | `/api/v1/admin/dlt/replay` | `X-Admin-Token` | `{limit?, dryRun?}` — тело необязательно | `200`, `DltReplayResponse` | `400`, `403` (токен), `503` (replay выключен) |
| `GET` | `/actuator/health[/liveness\|/readiness]` | — | — | `200` `UP` | `503` `DOWN` |
| `GET` | `/actuator/prometheus`, `/actuator/metrics` | — | — | `200` | — |

Контракты ответов:

```text
AccountResponse   { id, ownerName, currency, balance, status, createdAt, updatedAt }
TransferResponse  { id, fromAccountId, toAccountId, amount, currency, status,
                    description, statusReason, createdAt }
PageResponse      { content, page, size, totalElements, totalPages }
```

`statusReason` заполняется только для `FAILED` и `REJECTED`. `PageImpl` из Spring Data
наружу не отдаётся: контракт пагинации — собственный record, чтобы обновление Boot
не ломало клиентов.

### Идемпотентность

- `Idempotency-Key` обязателен, 8..64 символа. Повтор с тем же ключом и тем же телом
  возвращает `200` и сохранённый снимок ответа; с другим телом — `409`.
- Перевод и снимок ответа пишутся в одной транзакции, поэтому «полузаписанных» ключей нет.
- Снимок — состояние на момент создания (`PENDING`). Актуальный статус всегда читается
  через `GET /api/v1/transfers/{id}`, а не из повторного `POST`.

### Ошибки

Единый формат `ProblemDetail` (RFC 7807). `type` — стабильный URI, по нему можно ветвиться
в коде клиента, не парся `detail`.

| `type` | HTTP | Когда |
|---|---|---|
| `validation` | `400` | Bean Validation; в теле дополнительно карта `errors` по полям |
| `bad-request` | `400` | битый JSON, неверный UUID/enum/параметр, отсутствующий обязательный заголовок |
| `not-found` | `404` | нет ресурса или endpoint'а |
| `method-not-allowed` | `405` | неподдерживаемый HTTP-метод |
| `conflict` | `409` | идемпотентность, конкурентное изменение, нарушение констрейнта |
| `unsupported-media-type` | `415` | тело не `application/json` |
| `business-rule` | `422` | доменное правило: одинаковые счета, валюта, неактивный счёт |
| `forbidden` | `403` | неверный `X-Admin-Token` |
| `replay-disabled` | `503` | `DLT_REPLAY_ENABLED=false` |

```json
{
  "type": "https://api.payments.local/errors/validation",
  "title": "Validation failed",
  "status": 400,
  "detail": "Request validation failed",
  "timestamp": "2026-11-28T20:15:00Z",
  "errors": { "amount": "amount must be greater than 0" }
}
```

### Минимальный сценарий

```bash
# счёт с балансом 1000.00 RUB
curl -s -X POST localhost:8080/api/v1/accounts -H 'Content-Type: application/json' \
  -d '{"ownerName":"Alice","initialBalance":1000.00}'

# перевод: 201 -> через Kafka приходит решение антифрода
curl -s -X POST localhost:8080/api/v1/transfers \
  -H 'Content-Type: application/json' -H "Idempotency-Key: demo-$(date +%s)" \
  -d '{"fromAccountId":"<A>","toAccountId":"<B>","amount":100.00,"description":"rent"}'

# актуальный статус (PENDING -> COMPLETED)
curl -s localhost:8080/api/v1/transfers/<transferId>
```

## Как проходит перевод

1. `POST /api/v1/transfers` с заголовком `Idempotency-Key` создаёт перевод в статусе
   `PENDING`, сохраняет ответ и ставит событие в outbox — всё в одной транзакции.
   Деньги на этом шаге **не двигаются**.
2. Relay (по умолчанию раз в секунду) забирает `NEW`-строки outbox и публикует
   `TransferInitiatedEvent` в топик `transfer.initiated`.
3. Консьюмер антифрода (группа `payments-fraud-check`) применяет правила:
   лимит суммы и velocity (число переводов счёта за окно времени).
4. Решение сохраняется в `fraud_checks` — одна строка на перевод (`UNIQUE(transfer_id)`):

| Решение | Статус перевода | Что происходит с деньгами |
|---|---|---|
| `APPROVE` | `COMPLETED` | списание/зачисление под пессимистичными блокировками |
| `MANUAL_REVIEW` | `FRAUD_CHECK` | не двигаются, ждут ручного разбора |
| `REJECT` | `REJECTED` | не двигаются, причина — в `status_reason` |

Переводы в `FRAUD_CHECK` разбирает ревьюер через API — см. раздел «Ручной разбор».

Если одобренный перевод не удалось исполнить (например, на счёте уже нет денег),
он получает `FAILED`, причина также пишется в `status_reason`.

Повторная доставка события из Kafka безопасна: решение читается из `fraud_checks`,
а исполнение идемпотентно по статусу (`COMPLETED` -> no-op). Повторный
`POST` с тем же `Idempotency-Key` возвращает сохранённый снимок ответа (200);
актуальный статус читается через `GET /api/v1/transfers/{id}`.

## Ручной разбор (MANUAL_REVIEW)

Очередь разбора — тот же ресурс переводов с фильтром по статусу и пагинацией.
Сортировка фиксированная: FIFO по `created_at` ASC (старые заявки первыми),
`page` >= 0, `1 <= size <= 100`:

```bash
curl "http://localhost:8080/api/v1/transfers?status=FRAUD_CHECK&page=0&size=20"
```

Решение принимает ревьюер; `APPROVE` двигает деньги существующим исполнением
под пессимистичными блокировками, `REJECT` отклоняет перевод:

```bash
curl -X POST "http://localhost:8080/api/v1/transfers/<id>/review" \
  -H "Content-Type: application/json" \
  -H "X-Reviewer-Id: reviewer-1" \
  -d '{"action":"APPROVE","comment":"documents checked"}'
```

| Действие | Что происходит | Ответ |
|---|---|---|
| `APPROVE` | `execute()` под блокировками; не хватило денег -> `FAILED` | `200` + актуальный `TransferResponse` |
| `REJECT` | перевод отклонён, `status_reason = MANUAL_REVIEW_REJECT: <comment>` | `200` + актуальный `TransferResponse` |
| повторный review | перевод уже разобран (статус не `FRAUD_CHECK`) | `409` |

Контракт:
- `comment` обязателен для `REJECT` (максимум 500 символов), для `APPROVE` — опционален;
- `action` — строго `APPROVE` или `REJECT`, иначе `400`;
- `X-Reviewer-Id` обязателен, 1..100 символов. **Это заглушка identity:**
  значение не аутентифицируется, Spring Security появится отдельным шагом;
- `page`/`size` вне диапазона -> `400` (а не `500` из `PageRequest`);
- решение и исполнение — разные транзакции, поэтому бизнес-отказ исполнения
  не откатывает аудит: перевод получает `FAILED`, а запись о решении остаётся;
- повторный `review` для уже разобранного перевода -> `409`, деньги не двигаются
  второй раз.

Каждое решение append-only пишется в `transfer_reviews` (кто, когда, действие,
комментарий, из какого статуса) — одна строка на перевод (`UNIQUE(transfer_id)`).
Посмотреть историю:

```bash
docker compose exec postgres psql -U payments -d payments -c \
  "select transfer_id, action, reviewer, comment, previous_status, created_at
     from transfer_reviews order by created_at desc;"
```

## Ошибки, повторы и DLT

HTTP-ошибки возвращаются единым `ProblemDetail` (RFC 7807): `status`, `title`, `detail`,
стабильный `type` (`https://api.payments.local/errors/...`) и `timestamp`. Ошибки валидации
дополнительно содержат карту `errors` с именами полей. Один `@RestControllerAdvice`
покрывает 400 (валидация, битый JSON, неверный UUID/enum, отсутствующий заголовок),
404 (нет ресурса или endpoint'а), 405 (метод), 409 (идемпотентность, конкурентное
изменение), 415 (Content-Type) и 422 (бизнес-правило). Детали БД и парсера наружу не
попадают.

Если обработка сообщения падает, консьюмер повторяет попытку с экспоненциальной паузой:

| Попытка | Пауза перед попыткой |
|---|---|
| 1 | — |
| 2 | 1s |
| 3 | 2s |
| 4 | 4s |
| — | после исчерпания повторов сообщение уходит в `transfer.initiated.DLT` |

Всего 4 попытки (около 7 секунд). Пока идут повторы, партиция «стоит»: этот перевод
и всё, что попадёт в ту же партицию, ждут. Для переводов это осознанный компромисс —
порядок событий важнее пропускной способности (альтернатива — `@RetryableTopic`
с отдельными retry-топиками).

Ретраятся временные сбои: недоступность БД, таймаут или deadlock блокировок.
`ResourceNotFoundException` не ретраится: «перевод не найден» не станет правдой через
7 секунд, поэтому сообщение сразу уходит в DLT.

DLT-запись публикует `DeadLetterPublishingRecoverer` в топик с тем же числом партиций;
ключ — `transferId`, поэтому партиция та же, что у оригинала. В заголовках:
`kafka_dlt-original-topic`, `kafka_dlt-original-partition`, `kafka_dlt-original-offset`,
`kafka_dlt-original-consumer-group`, `kafka_dlt-exception-*`. Offset коммитится только
после успешной публикации в DLT — сообщение не теряется молча.

Битый JSON обрабатывается отдельно: `ErrorHandlingDeserializer` не роняет `poll()`,
а превращает ошибку в обычную ошибку записи. В DLT уезжают **исходные байты**
(отдельный шаблон с `ByteArraySerializer`), а партиция продолжает обрабатывать
следующие сообщения.

Посмотреть содержимое DLT:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic transfer.initiated.DLT \
  --from-beginning --property print.key=true --property print.headers=true
```

| Переменная | По умолчанию | Смысл |
|---|---|---|
| `KAFKA_TOPIC_TRANSFER_INITIATED_DLT` | `transfer.initiated.DLT` | топик мёртвых писем |
| `KAFKA_RETRY_MAX_RETRIES` | `3` | повторов после первой попытки |
| `KAFKA_RETRY_INITIAL_INTERVAL` | `1s` | первая пауза |
| `KAFKA_RETRY_MULTIPLIER` | `2.0` | множитель паузы |

## Replay DLT (админский endpoint)

Когда баг в обработчике уже исправлен, «ядовитые» сообщения нужно вернуть в работу.
Для этого есть операторский endpoint (тело запроса необязательное):

```bash
# 1. Сухой прогон: что было бы отправлено (dryRun=true по умолчанию)
curl -s -X POST localhost:8080/api/v1/admin/dlt/replay \
  -H 'X-Admin-Token: dev-token' -H 'Content-Type: application/json' \
  -d '{"limit":50}' | jq

# 2. Реальная отправка
curl -s -X POST localhost:8080/api/v1/admin/dlt/replay \
  -H 'X-Admin-Token: dev-token' -H 'Content-Type: application/json' \
  -d '{"limit":50,"dryRun":false}' | jq
```

Ответ — отчёт по каждой записи:

```json
{
  "dryRun": false, "scanned": 2, "replayed": 1, "wouldReplay": 0,
  "skipped": 1, "failed": 0, "truncated": false,
  "records": [
    {"partition": 1, "offset": 4, "key": "4f1c…", "outcome": "REPLAYED",
     "originalTopic": "transfer.initiated", "exceptionClass": "…ListenerExecutionFailedException"},
    {"partition": 2, "offset": 7, "key": "9ab0…", "outcome": "SKIPPED_MALFORMED",
     "originalTopic": "transfer.initiated", "exceptionClass": "…DeserializationException"}
  ]
}
```

| Исход | Что значит |
|---|---|
| `REPLAYED` | исходные байты опубликованы в `transfer.initiated` под тем же ключом |
| `WOULD_REPLAY` | dry-run: запись была бы опубликована |
| `SKIPPED_MALFORMED` | payload — не `TransferInitiatedEvent`; в топик не возвращаем, иначе DLT-пинг-понг |
| `SKIPPED_UNROUTABLE_TOPIC` | `kafka_dlt-original-topic` не совпал с нашим топиком (заголовки приходят из данных) |
| `SEND_FAILED` | брокер не подтвердил публикацию; остальные записи всё равно обработаны |

Ограничения и решения, которые важно помнить:

- **Повторяемость.** Отдельная группа `payments-dlt-replay`, `assign` + `seekToBeginning`,
  **offset'ы не коммитятся**: повторный вызов снова видит те же записи. Replay — at-least-once,
  защита от дублей лежит в домене (`UNIQUE(fraud_checks.transfer_id)`, `execute` для
  `COMPLETED` — no-op), а не в этом endpoint'е.
- **Защита.** Пока нет Spring Security, доступ закрыт общим секретом в заголовке
  `X-Admin-Token` (сравнение constant-time). `enabled=false` → 503 `replay-disabled`;
  `enabled=true` без токена → приложение не стартует (fail fast). В проде такой endpoint
  дополнительно закрывают сетью/mTLS.
- **Живой топик не засоряется.** Публикуем `ProducerRecord` без заголовков: `kafka_dlt-*`
  и exception-заголовки в `transfer.initiated` не переезжают.
- **Порядок.** Публикация идёт под тем же ключом (`transferId`), партиций у DLT столько же,
  сколько у исходного топика, поэтому событие возвращается в свою партицию.

| Переменная | По умолчанию | Смысл |
|---|---|---|
| `DLT_REPLAY_ENABLED` | `false` | kill switch админского replay |
| `DLT_REPLAY_TOKEN` | — | общий секрет для `X-Admin-Token` |
| `DLT_REPLAY_CONSUMER_GROUP` | `payments-dlt-replay` | группа читателя DLT |
| `DLT_REPLAY_DEFAULT_LIMIT` | `50` | записей за вызов, если `limit` не указан |
| `DLT_REPLAY_MAX_LIMIT` | `500` | верхняя граница; больше — урезается, в отчёте `truncated` |

## Надёжная публикация событий (Outbox)

Публикация «после коммита» (`@TransactionalEventListener(AFTER_COMMIT)`) давала at-most-once:
падение процесса между коммитом перевода и отправкой оставляло перевод в `PENDING`
без события. Шаг 14 заменяет её Transactional Outbox.

**Как устроено.**

1. `TransferService.create` в своей транзакции пишет строку в `outbox_messages` рядом с
   `transfers` и `idempotency_keys`. `OutboxWriter.append` помечен
   `@Transactional(propagation = MANDATORY)`: вызвать его вне транзакции нельзя, иначе
   событие закоммитилось бы отдельно от перевода.
2. `OutboxRelayScheduler` раз в `app.outbox.relay.interval` (по умолчанию `1s`) вызывает
   `OutboxRelayService.relayPending()`. Тот одним запросом забирает батч
   `WHERE status = 'NEW' AND next_attempt_at <= now() ORDER BY created_at, id LIMIT n
   FOR UPDATE SKIP LOCKED` и публикует строки по порядку.
3. После `ack` брокера строка становится `PUBLISHED` в той же транзакции. При отказе —
   `attempts += 1`, экспоненциальный `next_attempt_at` (5s -> 10s -> ... -> 5m),
   после `max-attempts` (10) строка паркуется в `FAILED` и ждёт человека.

Payload в БД — готовый JSON, а relay публикует его строкой (`StringSerializer`): релей не
парсит событие и не знает доменных классов, новый тип события не требует его правок.
На проводе байты те же, что раньше писал `JsonSerializer`, поэтому контракт консьюмера
не изменился.

**Что это меняет.**

| Было (`AFTER_COMMIT`) | Стало (outbox) |
|---|---|
| падение между коммитом и отправкой теряло событие | событие лежит в БД, потеря невозможна |
| повторов не было: `KafkaTemplate` отправлял один раз | до 10 попыток с backoff, затем `FAILED` |
| событие нельзя было увидеть до отправки | `SELECT * FROM outbox_messages WHERE aggregate_id = '<transferId>'` |
| публикация, не успевшая уйти при остановке, терялась | первый тик после старта дренирует backlog |

**Гарантия — at-least-once, а не exactly-once.** Окно: брокер подтвердил запись, процесс упал
до коммита отметки `PUBLISHED` — после рестарта строка уйдёт повторно. Дубли безопасны,
потому что домен идемпотентен: `UNIQUE(fraud_checks.transfer_id)` переиспользует решение,
исполнение `COMPLETED` перевода — no-op. Exactly-once дал бы только outbox с CDC (Debezium)
или Kafka transactions.

**Цена.** Публикация синхронная и внутри транзакции батча: строки заблокированы на время
сетевого вызова. Границы — `batch-size` и `send-timeout`; при полностью недоступном брокере
тик ограничен `send-timeout * batch-size`. Более строгий вариант — claim-токен и три фазы
(claim -> send -> mark) или отдельная таблица «в работе».

**Операции.**

```sql
-- что не ушло и почему
SELECT id, event_type, aggregate_id, attempts, last_error, next_attempt_at
FROM outbox_messages WHERE status IN ('NEW', 'FAILED') ORDER BY created_at;

-- вернуть припаркованную строку в работу после починки причины
UPDATE outbox_messages SET status = 'NEW', attempts = 0, next_attempt_at = now()
WHERE id = '<outbox-id>';
```

`PUBLISHED`-строки удаляются раз в час, если старше `retention` (7 дней). `FAILED` не
удаляются никогда: это очередь на ручной разбор, а не мусор.

| Переменная | По умолчанию | Смысл |
|---|---|---|
| `OUTBOX_RELAY_ENABLED` | `true` | kill switch релея; при `false` строки копятся в БД |
| `OUTBOX_RELAY_INTERVAL` | `1s` | период опроса = верхняя граница задержки доставки |
| `OUTBOX_RELAY_BATCH_SIZE` | `50` | строк на тик |
| `OUTBOX_RELAY_SEND_TIMEOUT` | `5s` | ожидание `ack` брокера |
| `OUTBOX_RELAY_MAX_ATTEMPTS` | `10` | после этого строка -> `FAILED` |
| `OUTBOX_RELAY_INITIAL_BACKOFF` / `OUTBOX_RELAY_MAX_BACKOFF` | `5s` / `5m` | экспоненциальная пауза между попытками |
| `OUTBOX_CLEANUP_ENABLED` | `true` | уборка опубликованных строк |
| `OUTBOX_CLEANUP_RETENTION` | `7d` | сколько хранить `PUBLISHED` |

## Метрики

Actuator открыт на `/actuator`: `health`, `info`, `metrics` и `prometheus`.
Метрики собирает Micrometer. Prometheus-регистр добавлен зависимостью, но одного
этого мало: экспорт включается явно (`management.prometheus.metrics.export.enabled=true`),
иначе Actuator регистрирует только `health`, `info`, `metrics`. Отдельный агент
для локального запуска не нужен:

```bash
curl -s localhost:8080/actuator/prometheus | grep '^payments_'
curl -s localhost:8080/actuator/metrics/payments.transfer.requests
```

| Метрика | Тип | Теги | Смысл |
|---|---|---|---|
| `payments.transfer.requests` | counter | `result=created\|replayed` | создан новый перевод или отдан повтор по `Idempotency-Key` |
| `payments.fraud.decisions` | counter | `decision=approve\|manual_review\|reject` | решение антифрода (включая переиспользованное при гонке) |
| `payments.transfer.execution.time` | timer | `result=success\|failed` | время исполнения вместе с коммитом транзакции |
| `payments.transfer.failures` | counter | `reason=insufficient_funds\|business_rule\|technical` | отказы исполнения по причине |
| `payments.review.decisions` | counter | `action=approve\|reject` | решения ручного разбора |
| `payments.dlt.publications` | counter | `reason=deserialization\|exception` | сообщения, реально опубликованные в DLT |
| `payments.dlt.replays` | counter | `outcome=replayed\|skipped_malformed\|skipped_unroutable_topic\|send_failed` | исход операторского replay DLT (dry-run не считается) |
| `payments.outbox.events` | counter | `result=published\|retried\|dead` | исход публикации строки outbox |

В Prometheus имена получают стандартные суффиксы: `payments_transfer_requests_total`,
`payments_transfer_execution_time_seconds_count`.

Правила, которые соблюдаются осознанно:

- в тегах только ограниченные enum-значения — ни `transferId`, ни суммы, ни ревьюера;
  иначе число временных серий в Prometheus растёт неограниченно;
- счётчики не участвуют в транзакциях БД: инкремент стоит после коммита (facade/decorator),
  поэтому метрика означает результат, а не попытку;
- таймер исполнения стоит снаружи `@Transactional`-бина и включает commit/flush —
  внутри метода он бы занижал латентность;
- метрика DLT инкрементится после успешной публикации копии, а не после исчерпания
  повторов, поэтому счётчик не врёт при сбое самого DLT;
- исключение из правила выше — `payments.outbox.events`: релей считает исход отправки
  внутри транзакции, потому что его интересует факт `ack` брокера, а не факт коммита отметки
  в БД; при откате коммита строка уйдёт повторно, и это честно видно в метрике.

## Health probes

```bash
curl -s localhost:8080/actuator/health/liveness
curl -s localhost:8080/actuator/health/readiness
```

| Проба | Что проверяет | Зачем так |
|---|---|---|
| `liveness` | только `livenessState` (процесс жив) | DOWN -> оркестратор перезапускает под. Внешние системы сюда не входят: иначе сбой БД вызывал бы шторм рестартов |
| `readiness` | `readinessState` + `db` + `kafka` | DOWN -> под убирают из балансировки. Без БД перевод не создать, без Kafka событие после коммита потеряется (at-most-once) |

Kafka-индикатор собственный (`observability/health`): в Boot 3.5.16 встроенного нет.
Он делает `AdminClient.describeCluster()` с таймаутом 2s, клиент создаётся один раз;
адрес брокера берётся из `KafkaAdmin` (Boot применяет к нему `KafkaConnectionDetails`),
поэтому в Testcontainers-тестах проба смотрит в контейнер, а не в `localhost:9092`.

`/actuator/health` отдаёт детали (`show-details: always`) — удобно локально.
В проде это внутренний эндпоинт: снаружи его закрывают или ставят `when-authorized`,
иначе видны хосты БД и брокера.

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
| `transfer.initiated` | `OutboxRelay` (публикует строку outbox) | `FraudCheckConsumer`, группа `payments-fraud-check` |
| `transfer.initiated.DLT` | `DeadLetterPublishingRecoverer` (после исчерпания повторов) | пока нет: разбор вручную через Kafka UI / console consumer |

## Структура пакетов

```
com.fintech.payments
├── config/       инфраструктурные бины (Kafka topics, producer, Jackson)
├── common/       общие исключения и ProblemDetail-хендлер (RFC 7807)
├── account/      счета: api / dto / domain / repository / service
├── transfer/     переводы: api / dto / domain / repository / mapper / service / event
├── idempotency/  защита от повторных запросов (Idempotency-Key)
├── fraud/        антифрод: config / domain / repository / service / messaging
├── review/       ручной разбор: api / dto / domain / repository / service
├── admin/        операторский replay DLT: api / dto / domain / service / kafka / security
├── outbox/       Transactional Outbox: domain / dto / repository / service / relay
├── observability/ метрики Micrometer (бизнес-события, исполнение, DLT)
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

## Тесты

Две фазы, разделённые по Maven-плагинам:

| Команда | Что запускается | Нужен Docker |
|---|---|---|
| `./mvnw test` | surefire, классы `*Test` — unit, Mockito и HTTP-срезы `@WebMvcTest` | нет |
| `./mvnw verify` | всё выше плюс failsafe, классы `*IT` — интеграционные на Testcontainers | да |

HTTP-контракт проверяется на двух уровнях. `@WebMvcTest`-срезы поднимают только MVC
(контроллер, Jackson, Bean Validation, `GlobalExceptionHandler`) с замоканным сервисом:
это быстро и не требует Docker. Сценарии, где важны реальные транзакции, блокировки,
констрейнты и Kafka, вынесены в IT.

Интеграционные тесты поднимают `postgres:16-alpine` и `apache/kafka:3.9.1` — те же версии,
что в `docker-compose.yml`. Контейнеры создаются как бины `@TestConfiguration`, стартуют один
раз на весь набор и подключаются через `@ServiceConnection`, поэтому в `application-it.yaml`
нет ни адресов, ни логинов, ни паролей.

| Класс | Что проверяет |
|---|---|
| `ApplicationContextIT` | контекст поднимается: Liquibase-миграции + `ddl-auto: validate` на реальном DDL |
| `AccountControllerTest` | валидация счёта, неверный UUID, 404, 405/415, `ProblemDetail` |
| `TransferControllerTest` | `Idempotency-Key`, валидация перевода, enum/UUID в параметрах, 409/422 |
| `TransferReviewControllerTest` | обязательный `X-Reviewer-Id`, валидация решения, 404/409 |
| `AccountApiIT` | дефолты и нормализация, границы длины/валюты/баланса, 415, неизвестный URL |
| `TransferApiIT` | REST -> БД -> Kafka -> антифрод -> БД, replay по `Idempotency-Key`, конфликт ключа |
| `TransferApiNegativeIT` | бизнес-правила, пагинация, недостаток средств -> `FAILED`, гонка одного ключа |
| `FraudFlowIT` | пороги правил: `APPROVE` / `MANUAL_REVIEW` / `REJECT` и балансы после каждого исхода |
| `TransferReviewFlowIT` | approve/reject, повторный разбор -> 409, аудит, конкурентные решения |
| `KafkaDltFlowIT` | «ядовитое» событие уходит в `transfer.initiated.DLT`, партиция продолжает работать |
| `DltReplayControllerTest` | обязательный `X-Admin-Token`, 403/503, `limit=0`, отчёт без тела запроса |
| `DltReplayAccessGuardTest` | kill switch, fail fast при пустом токене, отказ без утечки секрета |
| `DltReplayServiceTest` | dry-run не публикует, битый payload/чужой топик пропускаются, `SEND_FAILED` не рвёт отчёт |
| `DltReplayIT` | чтение DLT, возврат события в живой топик без `kafka_dlt-*`, застрявший `PENDING` -> `COMPLETED` |
| `OutboxMessageTest` | переходы состояний: backoff ниже лимита, `FAILED` после лимита, обрезка `last_error` |
| `OutboxWriterTest` | payload сериализуется в JSON, сбой сериализации не сохраняет строку |
| `OutboxRelayServiceTest` | публикация/ретрай/парковка, пустой батч не трогает брокер, прерывание, cleanup |
| `OutboxRelaySchedulerTest` | тик не падает при сбое БД, cleanup уважает kill switch и retention |
| `OutboxFlowIT` | планировщик публикует строку -> `COMPLETED`; откат создания не оставляет строк; повторный тик не дублирует; cleanup удаляет только `PUBLISHED` |

Первый запуск `verify` дольше: Testcontainers скачивает образы и стартует брокер.
Юнит-тесты работают с моками и не требуют ни Docker, ни запущенного `docker compose`.

Кастомные `ProducerFactory` и DLT-продюсер берут адрес брокера из `KafkaConnectionDetails`:
`@ServiceConnection` действует только на авто-конфигурацию Boot, а собственные фабрики без
этого писали бы в `localhost:9092`, пока консьюмер слушает контейнер.

## CI

GitHub Actions, workflow [`.github/workflows/ci.yml`](.github/workflows/ci.yml).
Проверяется ровно та же команда, что и локально:

```bash
./mvnw --batch-mode --no-transfer-progress verify
```

| Что | Как |
|---|---|
| Триггеры | `push` в `main`, `pull_request` в `main`, ручной запуск `workflow_dispatch` |
| Окружение | `ubuntu-latest`, Temurin JDK 21, кэш `~/.m2` по хешу `pom.xml` |
| Docker | с раннера: Testcontainers поднимает `postgres:16-alpine` и `apache/kafka:3.9.1` — те же образы, что в `docker-compose.yml` |
| Порядок | surefire `*Test` (unit, Docker не нужен) -> failsafe `*IT` (Postgres + Kafka в контейнерах) |
| Артефакты | `target/surefire-reports`, `target/failsafe-reports` — только при падении, хранение 7 дней |
| Экономия | `concurrency` + `cancel-in-progress`: новый пуш в ту же ветку отменяет предыдущий прогон; `timeout-minutes: 30` защищает от зависшего job |

Почему один job, а не два (unit отдельно от IT): `verify` всё равно прогоняет юнит-тесты
перед интеграционными, поэтому второй job запускался бы с `-Dmaven.test.skip.exec`-хаком
или с дублированием работы. Один последовательный прогон дешевле и повторяет локальную
команду один-в-один: «зелено на ноутбуке» = «зелено в CI».

Ограничения, о которых стоит помнить:

- образы контейнеров скачиваются на каждом прогоне (кэша Docker-слоёв нет) — первый
  `verify` в CI заметно дольше локального; лечится `docker save`/`docker load` в кэш
  Actions, но это усложняет workflow;
- `actions/*` подключены по major-тегу (`@v4`); в продакшене их пиннят по commit SHA —
  это supply-chain-защита, а не удобство;
- публикации образа и деплоя нет: сервис учебный, CI проверяет только качество кода.

## Ограничения и что дальше

Проект учебный, и это осознанная часть дизайна: лучше явно зафиксировать границы, чем
делать вид, что сервис готов принимать деньги клиентов. Ниже — что упрощено и как это
решается в продакшене.

| Область | Как сейчас | Что нужно в проде |
|---|---|---|
| Доставка событий | Transactional Outbox: строка `outbox_messages` пишется в транзакции перевода, relay публикует и ретраит. Гарантия — at-least-once: падение после `ack` брокера и до коммита отметки даёт повторную публикацию | CDC (Debezium) или Kafka transactions для exactly-once; вынос relay в отдельный воркер и партиционирование outbox |
| Эксплуатация outbox | строки `FAILED` возвращаются в работу SQL-ом вручную, API для redrive нет; relay держит блокировки на время публикации батча | admin-endpoint redrive (как у DLT), алерты на рост `NEW`/`FAILED`, claim-токен вместо блокировки на время сетевого вызова |
| Зависшие переводы | нет reconciler'а: `PENDING` после технического сбоя исполнения никто не добивает автоматически, повторный review даёт `409` | планировщик: «старые» `PENDING` → повторная постановка события или `FAILED` с причиной; saga с шагами |
| Дубли | at-least-once приходит от Kafka; дубли закрыты доменом (`UNIQUE(fraud_checks.transfer_id)`, исполнение `COMPLETED` — no-op) | те же инварианты + идемпотентность на шлюзе, outbox как единственный источник публикаций |
| Идемпотентность | `idempotency_keys` растёт без TTL, нет состояния `IN_FLIGHT` для параллельных запросов с одним ключом | TTL/партиционирование, статус `PROCESSING`, горячий слой в Redis |
| Аутентификация | `X-Reviewer-Id` и `X-Admin-Token` — заглушки: значение не аутентифицируется, ролей нет | Spring Security + OAuth2/JWT, роли `REVIEWER`/`ADMIN`, mTLS или приватная сеть для админки, неизменяемый audit trail |
| Учёт денег | одна валюта на перевод (иначе `422`), FX нет; ledger отсутствует — только `balance` счёта и запись перевода | мультивалютность с курсами, ledger двойной записи (`debit`/`credit`), сверка и отчётность |
| Конкурентность | `PESSIMISTIC_WRITE` держит строки счетов до коммита, пул 10 соединений, deadlock → `409` клиенту | короткие транзакции, retry на deadlock, лимиты на счёт, шардирование по счёту |
| Антифрод | правила в коде, пороги в yaml; velocity считает все переводы, включая `REJECTED`/`FAILED`; внешних скорингов нет | счётчики только по успешным, правила в конфиге/движке, списки и ML-скоринг, фидбек-луп по фроду |
| Kafka | PLAINTEXT, без SSL/SASL в собственных продюсерах; блокирующие ретраи останавливают партицию | SASL_SSL + `SslBundle`, non-blocking retry topics, алерты на рост DLT |
| Наблюдаемость | метрики и probes есть; трейсинга и structured logging нет; `/actuator/health` с деталями открыт | Micrometer Tracing/OTel, JSON-логи, actuator `when-authorized`, алерты на p95, DLT и `FAILED` |
| API | только `/v1`, без OpenAPI, offset-пагинация, нет rate limiting | springdoc-openapi, cursor-пагинация, rate limit на шлюзе, версионирование контрактов |
| CI/CD | нет Dockerfile, публикации образа и деплоя; e2e через реальный HTTP не гоняется | Jib/buildpacks, registry, Helm/K8s, smoke-тесты после деплоя, миграции отдельным шагом |
| Тесты | нет нагрузочных и contract-тестов; асинхронные сценарии на Awaitility (риск флаков на медленном раннере) | Gatling/k6, Pact, стабилизация ожиданий, Testcontainers Cloud |

### Порядок работ, если бы это был прод

1. **Reconciler «зависших» переводов** — единственный оставшийся сценарий «перевод застрял»
   (`outbox` уже закрыт шагом 14).
2. **Spring Security + ledger** — деньги клиентов невозможны без ролей, аудита и двойной записи.
3. **SASL_SSL и non-blocking retries** — безопасность транспорта и устойчивость партиции.
4. **Tracing и алерты** — без них инцидент в асинхронном потоке не диагностируется.
5. **CI/CD и нагрузочные тесты** — проверка не только логики, но и поведения под нагрузкой.

### Что уже закрыто честно

- идемпотентность на уровне БД: `UNIQUE(idempotency_keys.request_key)` + снимок ответа в одной транзакции;
- отсутствие deadlock при переводах: блокировка счетов в порядке возрастания `id`;
- at-least-once без двойного списания: решение читается из `fraud_checks`, `COMPLETED` — no-op;
- retry с экспоненциальной паузой, DLT и повторяемый (не одноразовый) replay;
- событие не теряется между коммитом и Kafka: outbox в одной транзакции с переводом,
  relay с backoff и парковкой `FAILED`, at-least-once без двойного списания;
- единый `ProblemDetail` на все ошибки, включая 405/415 и отсутствующие заголовки;
- схема БД только из Liquibase, `ddl-auto: validate` ловит расхождение Entity и DDL при старте;
- 249 тестов, из них 71 — интеграционные на реальных Postgres и Kafka, плюс зелёный CI на каждый пуш.

## Документация проекта

Технические заметки, журнал решений и чек-лист шагов ведутся локально в
`PROJECT_NOTES.local.md` и намеренно не коммитятся (см. `.gitignore`).
