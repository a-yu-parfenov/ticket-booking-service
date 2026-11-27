# 🎟️ Ticket Booking Service (Highload & Concurrency Reference)

**Ticket Booking Service** — это эталонный pet-проект на **Java 21** и **Spring Boot 3.3+**, демонстрирующий production-ready решения классических проблем распределенных систем и высоконагруженных приложений: **гонок данных (Race Conditions)**, **управления транзакциями**, **идемпотентности платежей** и **кластерной фоновой обработки**.

Проект спроектирован как интерактивная архитектурная база знаний для глубокой проработки тем уровня **Middle / Middle+ / Senior Java Developer**: помимо чистого кода и полного набора тестов, репозиторий включает **Architecture Decision Records (ADR)**, **Production Runbook**, технические гайды и подробные сворачиваемые разборы (`//region`) прямо рядом с кодом.

---

## 🛠️ Технологический стек

* **Core:** Java 21, Spring Boot 3.3+ (Web, Data JPA, Validation, AOP)
* **Database & Migrations:** PostgreSQL 16, Liquibase (`ddl-auto: validate`, отключенный OSIV)
* **Distributed Coordination & Caching:** Redis 7, Redisson (`RLock`), Spring Data Redis
* **Resilience & Error Handling:** Spring Retry (`@Retryable`), RFC 9457 (`ProblemDetail` через `@RestControllerAdvice`)
* **Frontend (Demo UI):** Встроенный интерактивный веб-интерфейс (`index.html`) для визуального тестирования стратегий
* **Testing:** JUnit 5, Testcontainers (Singleton PostgreSQL + Redis), `Hibernate Statistics` (контроль N+1), `MockMvc` (`@WebMvcTest`), `ExecutorService` + `CountDownLatch`
* **Infrastructure:** Docker, Docker Compose, Maven

---

## 🏗️ Ключевые архитектурные решения

### 1. Три стратегии борьбы с Race Condition при бронировании
При попытке 20+ пользователей одновременно забронировать последний билет система гарантирует строго **1 успешную бронь** без потери данных (*Lost Update*). В проекте реализованы и сравнены 3 подхода через паттерн **Strategy**:

| Стратегия | Механизм | Как работает под капотом | Когда применять в продакшене |
| :--- | :--- | :--- | :--- |
| **`optimisticStrategy`** | `@Version` + `@Retryable` | Выполняет `saveAndFlush()` с проверкой `WHERE id = ? AND version = ?`. При конфликте ловит `ObjectOptimisticLockingFailureException` и делает экспоненциальный ретрай с jitter. | **Низкая/средняя конкуренция** (редкие конфликты за одну строку), высокая нагрузка на чтение. |
| **`pessimisticStrategy`** | `LockModeType.PESSIMISTIC_WRITE` | Выполняет `SELECT ... FOR UPDATE` с ограничением `SET LOCAL lock_timeout = '3000'`. Выстраивает потоки в FIFO-очередь в PostgreSQL до коммита, защищая пул `HikariCP`. | **Высокая конкуренция** за одну запись (старт продаж на популярный концерт), когда ретраи тратят много CPU. |
| **`distributedLockStrategy`** | Redisson `RLock` + `TransactionTemplate` | Захватывает распределенный лок в Redis (Lua-скрипт + Pub/Sub + Watchdog) **строго до открытия транзакции БД** и освобождает **после коммита**. | **Кластер инстансов**, экстремальные распродажи (отсекаем очередь до БД) или работа с внешними API. |

> ⚠️ **Важный нюанс:** В `DistributedLockBookingStrategy` намеренно используется программный `TransactionTemplate` вместо декларативного `@Transactional`, чтобы исключить окно между снятием лока в Redis и коммитом в PostgreSQL.

---

### 2. Идемпотентная оплата и защита на стыке с фоновой очисткой
Эндпоинт `POST /api/v1/bookings/{id}/pay` защищен от двойного списания средств и от гонки с фоновой джобой отмены:
1. Принимает обязательный заголовок `Idempotency-Key` и атомарно захватывает его в Redis: `SET idempotency:payment:<key> "PROCESSING" NX EX 86400`.
2. Если запрос дублируется пока идет транзакция (`"PROCESSING"`), второй поток мгновенно получает `409 Conflict` без нагрузки на PostgreSQL; если транзакция уже завершена (`"COMPLETED"`), возвращается актуальный `200 OK` через `JOIN FETCH` (без открытия транзакции и без `LazyInitializationException`).
3. Внутри `TransactionTemplate` бронь читается с пессимистичной блокировкой (`findByIdWithLock` -> `FOR UPDATE`), что гарантирует безопасное расхождение с фоновой джобой (`FOR UPDATE SKIP LOCKED`) на границе истечения срока оплаты (`expires_at`).

---

### 3. Кластерная фоновая очистка без проблемы N+1
Фоновая задача (`@Scheduled`) регулярно освобождает билеты по просроченным броням (`expires_at < now()`):
* Используется модифицирующий **PostgreSQL CTE** (`WITH ... UPDATE ... RETURNING`) в связке с **`FOR UPDATE SKIP LOCKED`** и ручным инкрементом оптимистичной версии (`version = version + 1`).
* **1 SQL-запрос на батч и 0 загруженных сущностей в память JVM** (подтверждено регрессионным тестом через `Hibernate Statistics`).
* Позволяет горизонтально масштабировать сервис на **N инстансов** без внешних координаторов (вроде ShedLock): каждая реплика забирает свой батч, пропуская строки, заблокированные соседними подами или транзакциями оплаты.

---

### 4. Защита на уровне схемы БД (Defense in Depth)
В миграциях Liquibase реализованы:
* **Частичный уникальный индекс (`uk_bookings_active_ticket`)** на `bookings(ticket_id) WHERE status IN ('PENDING', 'PAID')` — на уровне ядра PostgreSQL запрещает две активные брони на один билет, но позволяет многократно перебронировать билет после истечения предыдущей брони (`EXPIRED`).
* **Компактный частичный индекс (`idx_bookings_pending_expires_at`)** по `expires_at WHERE status = 'PENDING'` для мгновенной работы фоновой джобы.
* **`CHECK`-ограничения** на валидность статусов и неотрицательную цену билета.

---

## 🖥️ Встроенный веб-интерфейс

В проект встроен легкий интерактивный веб-интерфейс (`src/main/resources/static/index.html`), доступный после запуска по адресу:
👉 **`http://localhost:8080/`**

Через UI можно в реальном времени:
* Просматривать список мероприятий, мест, цен и текущих статусов билетов (`AVAILABLE`, `RESERVED`, `SOLD`).
* Выбирать стратегию бронирования (`optimisticStrategy`, `pessimisticStrategy`, `distributedLockStrategy`) и оформлять бронь.
* Проводить оплату с автоматической генерацией `Idempotency-Key` и тестировать повторную отправку запроса.

---

## 📂 Структура проекта

```text
ticket-booking-service/
├── docker-compose.yml              # PostgreSQL 16 + Redis 7 для локального запуска
├── pom.xml
├── README.md
├── docs/                           # Архитектурная документация и шпаргалки
│   ├── adr/                        # Architecture Decision Records (ADR-001..003)
│   └── guides/                     # Runbook по высоким нагрузкам, гайды по CTE, MVCC, @Transactional
└── src/
    ├── main/
    │   ├── java/com/example/booking/
    │   │   ├── config/             # Конфигурация Clock и пула TaskScheduler
    │   │   ├── controller/         # REST API, Java Records DTO и GlobalExceptionHandler (RFC 9457)
    │   │   ├── entity/             # JPA-сущности (Event, Ticket с @Version, Booking)
    │   │   ├── job/                # Фоновая джоба и транзакционный батч-сервис очистки
    │   │   ├── repository/         # Spring Data JPA репозитории (FOR UPDATE, SKIP LOCKED, JOIN FETCH)
    │   │   └── service/
    │   │       ├── PaymentService.java   # Идемпотентная оплата (Redis SET NX + TransactionTemplate)
    │   │       └── strategy/             # 3 реализации конкурентного бронирования
    │   └── resources/
    │       ├── application.yml
    │       ├── db/changelog/       # Миграции Liquibase (таблицы, частичные индексы, CHECK-констрейнты)
    │       └── static/
    │           └── index.html      # Встроенный веб-интерфейс для ручного тестирования
    └── test/java/com/example/booking/
        ├── AbstractIntegrationTest.java                  # Singleton Testcontainers + очистка БД/Redis
        ├── ConcurrencyBookingIntegrationTest.java        # Гонка 20 потоков на 1 билет для всех стратегий
        ├── PaymentServiceIntegrationTest.java            # Идемпотентность, TTL-защита, откат ключей, 10 потоков
        ├── PaymentVsExpirationRaceIntegrationTest.java   # Стресс-гонка (20 раундов) оплаты против фоновой джобы
        ├── TicketRebookingLifecycleIntegrationTest.java  # Полный цикл перебронирования после истечения TTL
        ├── BookingExpirationJobNPlusOneTest.java         # Контроль количества SQL-запросов (Hibernate Statistics)
        ├── BookingExpirationBatchIntegrationTest.java    # Многобатчевая очистка (250 броней -> 3 батча)
        ├── BookingControllerWebMvcTest.java              # Изолированные тесты веб-слоя (@WebMvcTest)
        └── GlobalExceptionHandlerWebMvcTest.java         # Проверка маппинга исключений в HTTP 400/404/409
```

---

## 🚀 Быстрый старт

### Требования
* **JDK 21+**
* **Docker** и **Docker Compose** (должен быть запущен Docker Desktop / Docker Engine)
* **Maven 3.9+** (или встроенный Maven в IntelliJ IDEA)

### 1. Запуск инфраструктуры (PostgreSQL + Redis)
```bash
docker-compose up -d
```

### 2. Запуск приложения и веб-интерфейса
```bash
mvn spring-boot:run
```
При старте Liquibase автоматически применит миграции, создаст таблицы, индексы и загрузит тестовые мероприятия и билеты. После запуска откройте в браузере **`http://localhost:8080/`**.

### 3. Запуск всех тестов (Unit + WebMvc + Testcontainers)
Интеграционные тесты автоматически поднимают изолированные Singleton-контейнеры PostgreSQL и Redis:
```bash
mvn test
```

---

## 🔌 Примеры API-запросов

### Получить список билетов
```bash
curl http://localhost:8080/api/v1/bookings/tickets
```

### Создать бронь (`optimisticStrategy`, `pessimisticStrategy`, `distributedLockStrategy`)
```bash
curl -X POST http://localhost:8080/api/v1/bookings \
  -H "Content-Type: application/json" \
  -d '{
    "ticketId": 1,
    "userId": "user-123",
    "strategy": "pessimisticStrategy"
  }'
```

### Оплатить бронь (с ключом идемпотентности)
```bash
curl -X POST http://localhost:8080/api/v1/bookings/1/pay \
  -H "Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000"
```

---

## 📚 Документация и навигация по коду в IntelliJ IDEA

1. **Архитектурная документация (`docs/`):**
   * [docs/adr/README.md](docs/adr/README.md) — реестр архитектурных решений (ADR-001..003).
   * В папке `docs/guides/` собраны **Production Runbook** (диагностика инцидентов и расчёт пула `HikariCP`) и глубокие шпаргалки по PostgreSQL CTE, уровням изоляции MVCC, `@Transactional` и `java.util.concurrent`.
2. **Интерактивные разборы в коде (`//region ... //endregion`):**
   * Ключевые классы и тесты содержат сворачиваемые блоки с разбором фактических SQL-запросов, таймаутов, механизмов Redis/Redisson и подводных камней.
   * **Свернуть все регионы в IntelliJ IDEA:** `Ctrl + Shift + -` (`Cmd + Shift + -` на macOS).
   * **Развернуть все регионы:** `Ctrl + Shift + +` (`Cmd + Shift + +` на macOS).
   * Чтобы регионы сворачивались автоматически при открытии файлов: *Settings → Editor → General → Code Folding → Custom folding regions*.
