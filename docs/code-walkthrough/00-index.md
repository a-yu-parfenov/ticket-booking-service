# 🧭 Code Walkthrough: Архитектурная карта кода (`ticket-booking-service`)

> **О чём этот раздел:** Подробные интерактивные разборы ключевых классов, SQL-запросов, конфигураций и интеграционных тестов проекта. Каждый файл устроен по принципу «чистый фрагмент кода + свёрнутый разбор `<details>`» и раскрывает внутреннюю механику работы **PostgreSQL**, **Redis (Redisson)**, **Hibernate / JPA**, **Spring AOP** и **Testcontainers**.

---

## 🗺️ 1. Как устроен сервис с точки зрения бизнеса и потоков данных

Сервис решает задачу **безопасной продажи билетов в условиях высокой конкуренции**, когда десятки пользователей одновременно пытаются купить одно и то же место. Весь жизненный цикл билета строится вокруг четырёх ключевых бизнес-потоков:

```text
1. Витрина билетов:   GET  /api/v1/bookings/tickets  ──► BookingController ──► TicketRepository (JOIN FETCH)
2. Бронирование:      POST /api/v1/bookings          ──► BookingController ──► BookingStrategy (3 алгоритма) ──► PostgreSQL / Redis
3. Оплата брони:      POST /api/v1/bookings/{id}/pay ──► BookingController ──► PaymentService (Redis SET NX + FOR UPDATE)
4. Авто-отмена броней: @Scheduled (каждые 60 сек)     ──► BookingExpirationJob ──► BatchService ──► PostgreSQL CTE (SKIP LOCKED)
```

### Где и какая бизнес-задача решается в коде:
* **Просмотр витрины (`BookingController` → `TicketRepository`):** отдаёт список мест с названиями мероприятий одним SQL-запросом (`JOIN FETCH`), не удерживая соединение с БД на время сериализации JSON (`open-in-view: false`).
* **Захват билета на 5 минут (`BookingStrategy` — 3 реализации):** переводит место из `AVAILABLE` в `RESERVED` и создаёт бронь `PENDING` с дедлайном `expiresAt = now + 5 мин`. Выбор механизма защиты от двойной продажи (*Optimistic*, *Pessimistic* или *Distributed Lock*) задаётся в запросе.
* **Идемпотентная оплата (`PaymentService`):** защищает от двойного списания при ретраях или двойном клике через ключ `Idempotency-Key` в Redis (`SET NX`), проверяет, что 5 минут ещё не истекли, и финализирует агрегат (`Booking -> PAID`, `Ticket -> SOLD`).
* **Возврат невыкупленных мест в продажу (`BookingExpirationJob` → `BookingExpirationBatchService` → `BookingRepository`):** раз в минуту находит просроченные брони (`expires_at < now`) батчами по 100 штук и одним атомарным PostgreSQL CTE переводит их в `EXPIRED`, возвращая билеты в статус `AVAILABLE` для новых покупателей.

---

## 🏗️ 2. Инфраструктура и конфигурация (`infra` & `config`)

| Разбор | Исходный файл | Ключевые темы под капотом |
| :--- | :--- | :--- |
| [**`docker-compose.yml`**](./infra/docker-compose.md) | [`docker-compose.yml`](../../docker-compose.yml) | Локальное окружение `PostgreSQL 16` + `Redis 7`, проброс портов `5433:5432`, именованные тома (`volumes`) и персистентность `AOF` (`--appendonly yes`). |
| [**`AppConfig`**](./config/app-config.md) | [`AppConfig.java`](../../src/main/java/com/example/booking/config/AppConfig.java) | Порядок AOP-прокси (`@EnableRetry` снаружи `@Transactional`), системный вызов `vDSO` в `Clock.systemUTC()` и изолированный `ThreadPoolTaskScheduler`. |

---

## 🌐 3. Веб-слой и бизнес-логика (`controller` & `service`)

| Разбор | Исходный файл | Ключевые темы под капотом |
| :--- | :--- | :--- |
| [**`BookingController`**](./controller/booking-controller.md) | [`BookingController.java`](../../src/main/java/com/example/booking/controller/BookingController.java) | Паттерн Strategy через Spring DI (`Map<String, BookingStrategy>`), REST-семантика (`201` vs `200`), передача `Idempotency-Key` в заголовке и защита от `N+1`. |
| [**`PaymentService`**](./service/payment-service.md) | [`PaymentService.java`](../../src/main/java/com/example/booking/service/PaymentService.java) | Атомарный захват ключа в Redis (`SET NX EX 86400`), fast-path для `COMPLETED` без транзакции, ленивая проверка TTL и стык с фоновой джобой. |

---

## 🔐 4. Стратегии конкурентного бронирования (`service/strategy`)

| Разбор | Исходный файл | Ключевые темы под капотом |
| :--- | :--- | :--- |
| [**`OptimisticBookingStrategy`**](./service/strategy/optimistic-strategy.md) | [`OptimisticBookingStrategy.java`](../../src/main/java/com/example/booking/service/strategy/OptimisticBookingStrategy.java) | Версионирование строк (`@Version`), принудительный сброс `saveAndFlush()` до `INSERT` с `IDENTITY`, `@Retryable` + Jitter против эффекта «громового стада» и `@Recover`. |
| [**`PessimisticBookingStrategy`**](./service/strategy/pessimistic-strategy.md) | [`PessimisticBookingStrategy.java`](../../src/main/java/com/example/booking/service/strategy/PessimisticBookingStrategy.java) | Честная FIFO-очередь в PostgreSQL (`SELECT ... FOR UPDATE`), два уровня таймаутов (`@Transactional(timeout)` vs `lock_timeout`), коды `SQLState` (`55P03` / `40P01`) и диагностика блокировок. |
| [**`DistributedLockBookingStrategy`**](./service/strategy/distributed-lock-strategy.md) | [`DistributedLockBookingStrategy.java`](../../src/main/java/com/example/booking/service/strategy/DistributedLockBookingStrategy.java) | Hash-структура лока в Redis, атомарные Lua-скрипты, ожидание через Pub/Sub без Spin-Lock, таймер **Watchdog** на Netty и матрёшка `RLock` вокруг `TransactionTemplate`. |

---

## 🗄️ 5. Слой доступа к данным и фоновые задачи (`repository` & `job`)

| Разбор | Исходный файл | Ключевые темы под капотом |
| :--- | :--- | :--- |
| [**`TicketRepository`**](./repository/ticket-repository.md) | [`TicketRepository.java`](../../src/main/java/com/example/booking/repository/TicketRepository.java) | Отключённый OSIV (`open-in-view: false`), `JOIN FETCH` против `LazyInitializationException` и `N+1`, все режимы `LockModeType`, PostgreSQL **MVCC** и устройство пула **HikariCP**. |
| [**`BookingRepository`**](./repository/booking-repository.md) | [`BookingRepository.java`](../../src/main/java/com/example/booking/repository/BookingRepository.java) | Модифицирующий PostgreSQL CTE (`WITH ... UPDATE ... RETURNING`) с `FOR UPDATE SKIP LOCKED`, ручной инкремент `version + 1`, флаги `@Modifying` и блокировка двух таблиц при оплате. |
| [**`BookingExpirationJob`**](./job/booking-expiration-job.md) | [`BookingExpirationJob.java`](../../src/main/java/com/example/booking/job/BookingExpirationJob.java) | Эволюция от ORM-цикла с `N+1` к кластерному CTE-батчингу без ShedLock, частичный индекс PostgreSQL, `fixedDelay` vs `fixedRate` и предохранители `MAX_BATCHES` + `TIME_BUDGET`. |
| [**`BookingExpirationBatchService`**](./job/booking-expiration-batch-service.md) | [`BookingExpirationBatchService.java`](../../src/main/java/com/example/booking/job/service/BookingExpirationBatchService.java) | Обход ловушки **Spring AOP Self-Invocation** (выделение батча в отдельный бин для коротких транзакций) и единый источник времени `Clock`. |

---

## 🧪 6. Интеграционное и модульное тестирование (`test`)

| Разбор | Исходный файл | Ключевые темы под капотом                                                                                                                                                         |
| :--- | :--- |:----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [**`AbstractIntegrationTest`**](./test/abstract-integration-test.md) | [`AbstractIntegrationTest.java`](../../src/test/java/com/example/booking/AbstractIntegrationTest.java) | Паттерн **Singleton Testcontainers**, сторож Ryuk, `@ServiceConnection`, кэширование `ApplicationContext`, `deleteAllInBatch()` и безопасная очистка Redis через `RedisCallback`. |
| [**`TestClockConfig`**](./test/test-clock-config.md) | [`TestClockConfig.java`](../../src/test/java/com/example/booking/config/TestClockConfig.java) | Подмена неизменяемого `Clock` на «машину времени» `MutableClock` через `@TestConfiguration` + `@Primary` и диагностика контекста через `ApplicationReadyEvent`.                   |
| [**`BookingControllerWebMvcTest`**](./test/booking-controller-webmvc-test.md) | [`BookingControllerWebMvcTest.java`](../../src/test/java/com/example/booking/BookingControllerWebMvcTest.java) | Изолированный Web Slice (`@WebMvcTest` + `MockMvc`), сборка `Map<String, BookingStrategy>` из именованных `@MockBean(name = "...")` и проверка JSON-контракта.                    |
| [**`ConcurrencyBookingIntegrationTest`**](./test/concurrency-booking-integration-test.md) | [`ConcurrencyBookingIntegrationTest.java`](../../src/test/java/com/example/booking/ConcurrencyBookingIntegrationTest.java) | Механика «стартового пистолета» на 3 барьерах `CountDownLatch` (20 потоков × 3 стратегии), детерминированная гонка со `@SpyBean` и честный Black-Box тест без моков.              |
| [**`PaymentServiceIntegrationTest`**](./test/payment-service-integration-test.md) | [`PaymentServiceIntegrationTest.java`](../../src/test/java/com/example/booking/PaymentServiceIntegrationTest.java) | Сквозной Happy Path, защита от оплаты в «сером окне» до запуска джобы, шквал из 10 потоков (`PROCESSING` → `COMPLETED`) и откат ключа в Redis при сбое БД.                        |
| [**`PaymentVsExpirationRaceIntegrationTest`**](./test/payment-vs-expiration-race-test.md) | [`PaymentVsExpirationRaceIntegrationTest.java`](../../src/test/java/com/example/booking/PaymentVsExpirationRaceIntegrationTest.java) | Управляемая гонка 20 раундов на границе TTL (`MutableClock` + `FOR UPDATE` vs `SKIP LOCKED`) и контроль строгого инварианта агрегата без «билетов-призраков».                     |
| [**`BookingExpirationJobNPlusOneTest`**](./test/booking-expiration-n-plus-one-test.md) | [`BookingExpirationJobNPlusOneTest.java`](../../src/test/java/com/example/booking/BookingExpirationJobNPlusOneTest.java) | Регрессионный контроль производительности через `Hibernate Statistics` (16 запросов → 1 запрос, 10 сущностей → 0 сущностей) и сравнение с `datasource-proxy`.                     |
| [**`BookingExpirationBatchIntegrationTest`**](./test/booking-expiration-batch-test.md) | [`BookingExpirationBatchIntegrationTest.java`](../../src/test/java/com/example/booking/BookingExpirationBatchIntegrationTest.java) | Проверка многобатчевого цикла `do-while` на 250 просроченных бронях (`100 + 100 + 50` = ровно 3 SQL-запроса), оптимизация подготовки `saveAll` и контроль `@Version`.             |
| [**`TicketRebookingLifecycleIntegrationTest`**](./test/ticket-rebooking-lifecycle-test.md) | [`TicketRebookingLifecycleIntegrationTest.java`](../../src/test/java/com/example/booking/TicketRebookingLifecycleIntegrationTest.java) | Сквозной E2E-цикл смены покупателя после истечения TTL, траектория версий `@Version` (`0 → 1 → 2 → 3 → 4`) и работа частичного уникального индекса PostgreSQL.                        |