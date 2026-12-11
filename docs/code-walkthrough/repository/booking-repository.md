# 🗄️ Code Walkthrough: `BookingRepository`

> **Исходный код:** [`BookingRepository.java`](../../../src/main/java/com/example/booking/repository/BookingRepository.java)
> **Цель интерфейса:** Инкапсулировать высокопроизводительные SQL/JPQL-запросы с управлением строчными блокировками PostgreSQL (`FOR UPDATE`, `SKIP LOCKED`), оптимистичным версионированием (`version + 1`) и защитой от проблемы `N+1` (`JOIN FETCH`).

---

## 🏗️ 1. Архитектурный обзор: как запросы репозитория защищают стык оплаты и фоновой очистки

```text
[Фоновая джоба: CTE + SKIP LOCKED] ──► Блокирует и обновляет строки (bookings + tickets) за 1 SQL-запрос
               │
               ├── (если оплата уже заблокировала бронь через FOR UPDATE) ──► SKIP LOCKED пропускает её!
               └── (если джоба успела первой) ──► PaymentService ждёт на FOR UPDATE и видит EXPIRED
```

---

## 🔍 2. Пошаговый разбор методов

### Шаг 1. Модифицирующий PostgreSQL CTE без проблемы N+1 (`releaseExpiredBookingsBatch`)

```java
@Modifying(clearAutomatically = true, flushAutomatically = true)
@Query(value = """
        WITH expired_bookings AS (
            UPDATE bookings
            SET status = 'EXPIRED'
            WHERE id IN (
                SELECT id
                FROM bookings
                WHERE status = 'PENDING'
                  AND expires_at < :now
                ORDER BY expires_at ASC
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            RETURNING ticket_id
        )
        UPDATE tickets
        SET status = 'AVAILABLE',
            version = version + 1
        WHERE id IN (SELECT ticket_id FROM expired_bookings)
            AND status = 'RESERVED'
        """, nativeQuery = true)
int releaseExpiredBookingsBatch(@Param("now") OffsetDateTime now, @Param("limit") int limit);
```

<details>
<summary>⚡ <b>Показать разбор: как работает CTE + RETURNING, ручной version + 1 и флаги @Modifying</b></summary>

1. **Две таблицы за 1 SQL-запрос и 0 сущностей в памяти JVM:**
    * Подзапрос `SELECT id ... FOR UPDATE SKIP LOCKED` атомарно находит до `:limit` просроченных броней, пропуская строки, которые прямо сейчас обрабатываются другими подами или `PaymentService`.
    * Внешний `UPDATE bookings ... RETURNING ticket_id` переводит их в `EXPIRED` и передаёт список `ticket_id` в основной `UPDATE tickets`, который возвращает билеты в продажу (`AVAILABLE`).
    * В результате Hibernate не загружает ни одной сущности в JVM (нет затрат памяти и проблемы `N+1`).
2. **Зачем нужен ручной инкремент `version = version + 1`:**
    * Нативный SQL обходит Hibernate и не обновляет колонку `@Version` автоматически.
    * Ручной инкремент `version + 1` гарантирует, что если какой-то поток в `OptimisticBookingStrategy` прочитал этот билет до его освобождения, при попытке сохранить старую версию он корректно получит `ObjectOptimisticLockingFailureException`.
3. **Зачем нужны флаги `@Modifying(clearAutomatically = true, flushAutomatically = true)`:**
    * `flushAutomatically = true` — сбрасывает накопленные изменения из `Persistence Context` в БД *до* выполнения нативного запроса.
    * `clearAutomatically = true` — очищает кэш первого уровня Hibernate *после* нативного `UPDATE`, чтобы в памяти JVM не остались сущности с устаревшими статусами `PENDING` / `RESERVED`.

</details>

---

### Шаг 2. Пессимистичная блокировка при оплате (`findByIdWithLock`)

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
Optional<Booking> findByIdWithLock(@Param("id") Long id);
```

<details>
<summary>🔒 <b>Показать разбор: почему FOR UPDATE блокирует обе таблицы и предотвращает «билет-призрак»</b></summary>

1. **Какой SQL генерирует Hibernate:**
   ```sql
   SELECT b.*, t.*
   FROM bookings b
   JOIN tickets t ON t.id = b.ticket_id
   WHERE b.id = ?
   FOR UPDATE;
   ```
2. **Блокировка обеих строк одновременно:**
   В PostgreSQL `FOR UPDATE` без указания `OF <table_name>` вешает эксклюзивный строчный лок (`Row-Level Lock`) **сразу на обе строки**: и в `bookings`, и в `tickets`.
3. **Защита на стыке с фоновой джобой (`PaymentVsExpirationRaceIntegrationTest`):**
    * *Без этой блокировки* в секунду истечения `expires_at` оплата могла бы перевести бронь в `PAID`, а параллельная джоба — освободить билет в `AVAILABLE` (или вызвать падение оплаты по `@Version`).
    * *С `FOR UPDATE`* оплата и джоба строго сериализуются: если оплата захватила строку первой, джоба пропустит её благодаря `SKIP LOCKED`; если джоба сработала первой, оплата подождёт снятия лока, увидит статус `EXPIRED` и штатно откажет.
4. **Обязательное требование транзакции:**
   Вызов `@Lock(LockModeType.PESSIMISTIC_WRITE)` вне открытой транзакции выбросит `TransactionRequiredException` — в `PaymentService` это гарантируется через `transactionTemplate.execute(...)`.

</details>

---

### Шаг 3. Лёгкое чтение без блокировок для идемпотентных ретраев (`findByIdWithTicket`)

```java
@Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
Optional<Booking> findByIdWithTicket(@Param("id") Long id);
```

<details>
<summary>🚀 <b>Показать разбор: зачем нужен отдельный метод без @Lock</b></summary>

Когда в `PaymentService` приходит повторный запрос с уже завершённым ключом идемпотентности (`"COMPLETED"`), нам нужно лишь вернуть актуальное состояние оплаченной брони:
* Открывать транзакцию и вешать `FOR UPDATE` здесь избыточно.
* Но `JOIN FETCH b.ticket` по-прежнему необходим: при отключённом OSIV (`spring.jpa.open-in-view: false`) обращение маппера `BookingResponseDto.from(booking)` к `booking.getTicket()` вне транзакции вызвало бы `LazyInitializationException`.

</details>
