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

## Локальная инфраструктура

| Сервис | Адрес | Учётные данные |
|---|---|---|
| PostgreSQL | `localhost:5432` | `payments` / `payments`, БД `payments` |
| Kafka (EXTERNAL listener) | `localhost:9092` | — |
| Kafka (INTERNAL listener) | `kafka:29092` (внутри docker-сети) | — |
| Kafka UI | http://localhost:8090 | — |

Kafka запущена в режиме KRaft: один процесс выполняет роли `broker` и `controller`,
ZooKeeper не используется. Автосоздание топиков отключено — топики создаются приложением явно.

## Структура пакетов

```
com.fintech.payments
├── config/       инфраструктурные бины (Kafka topics, error handling, Jackson)
├── common/       общие DTO, исключения, ProblemDetail-хендлер, работа с деньгами
├── account/      счета: api / dto / domain / repository / service
├── transfer/     переводы: api / dto / domain / repository / mapper / service / event
├── idempotency/  защита от повторных запросов (Idempotency-Key)
├── fraud/        антифрод-правила и сервис проверки
└── messaging/    Kafka-продюсеры и консьюмеры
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
