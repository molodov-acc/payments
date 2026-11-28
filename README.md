# Payment Processing Service

[![CI](https://github.com/molodov-acc/payments/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/molodov-acc/payments/actions/workflows/ci.yml)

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

# 4. тесты: юнит-быстро (без Docker), полный прогон — на Testcontainers
./mvnw test        # только unit (*Test), инфраструктура не нужна
./mvnw verify      # unit + интеграционные (*IT) на Postgres/Kafka в контейнерах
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
  повторов, поэтому счётчик не врёт при сбое самого DLT.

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
| `transfer.initiated` | `TransferEventPublisher` (после коммита БД) | `FraudCheckConsumer`, группа `payments-fraud-check` |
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

## Документация проекта

Технические заметки, журнал решений и чек-лист шагов ведутся локально в
`PROJECT_NOTES.local.md` и намеренно не коммитятся (см. `.gitignore`).
