# 🔒 Code Walkthrough: `PessimisticBookingStrategy`

> **Исходный код:** [`PessimisticBookingStrategy.java`](../../../../src/main/java/com/example/booking/service/strategy/PessimisticBookingStrategy.java)
> **Цель класса:** Обеспечить строгую последовательную обработку запросов на уровне самой СУБД (`SELECT ... FOR UPDATE`) при высокой конкуренции за одну строку, защитив пул соединений `HikariCP` с помощью `lock_timeout` и `@Transactional(timeout = 5)`.

---

## 🏗️ 1. Архитектурный обзор: очередь FIFO в PostgreSQL вместо CPU-ретраев

```text
Поток А: [BEGIN TX] ──► [SELECT ... FOR UPDATE] ──► Захватил лок (0 мс) ──► [UPDATE + INSERT + COMMIT] (лок снят)
                                                                                                         │
Поток Б: [BEGIN TX] ──► [SELECT ... FOR UPDATE] ──► ⏳ Ждёт в очереди PostgreSQL (до 3000 мс) ───────────┘
                                                                └──► Просыпается ──► Видит RESERVED ──► ❌ Отказ
```

<details>
<summary>🧠 <b>Показать разбор: фактические SQL-запросы, почему не нужен saveAndFlush() и риски Deadlock</b></summary>

### 1. Какую проблему решаем
При высокой конкуренции за один билет (*High Contention* — например, старт продаж на популярный концерт) оптимистичная блокировка тратит много CPU на холостые ретраи. Пессимистичная блокировка выстраивает потоки в **честную FIFO-очередь прямо внутри PostgreSQL**.

### 2. Жизненный цикл и SQL-запросы под капотом
1. **Открытие транзакции (`@Transactional(timeout = 5)`):**
   Spring берёт свободный `Connection` из пула `HikariCP` и выполняет `BEGIN` (`setAutoCommit(false)`).
2. **Захват эксклюзивного строчного лока (`Row-Level Lock`):**
   ```sql
   SET LOCAL lock_timeout = '3000';
   SELECT id, event_id, price, seat_number, status, version FROM tickets WHERE id = 1 FOR UPDATE;
   ```
    * **Поток А** первым доходит до строки `id = 1`, вешает эксклюзивную блокировку и продолжает выполнение.
    * **Потоки Б, В, Г** замирают внутри PostgreSQL на этом `SELECT`, не расходуя CPU в JVM.
3. **Обновление и освобождение лока при `COMMIT`:**
   ```sql
   UPDATE tickets SET status = 'RESERVED', version = 1 WHERE id = 1;
   INSERT INTO bookings (...) VALUES (...);
   COMMIT; -- В этот момент PostgreSQL снимает строчный лок!
   ```
   Следующий поток в очереди (Поток Б) мгновенно просыпается, получает из БД **уже обновлённую версию строки** (`status = 'RESERVED'`) и выбрасывает бизнес-исключение `IllegalStateException("Ticket is not available")`.

### 3. Почему здесь НЕ нужен `saveAndFlush()` (в отличие от `OptimisticBookingStrategy`)
Защита от гонки сработала **ещё на этапе чтения** (`SELECT ... FOR UPDATE`). Пока наша транзакция не сделает `COMMIT`, ни один другой поток не сможет прочитать эту строку через `FOR UPDATE` или изменить её. Отложенный `flush` при выходе из метода здесь абсолютно безопасен.

### 4. Подводные камни (Deadlock и истощение пула соединений)
* **Риск взаимной блокировки (*Deadlock*):** если Транзакция 1 блокирует Билет №1 → Билет №2, а Транзакция 2 наоборот (№2 → №1), PostgreSQL обнаружит цикл ожидания и принудительно откатит одну из транзакций. *Правило:* всегда блокировать несколько записей в детерминированном порядке (`ORDER BY id ASC`).
* **Connection Pool Starvation:** каждый ждущий в очереди поток удерживает активный `Connection` из `HikariCP`. Поэтому критически важно ограничивать время ожидания через `lock_timeout` (или использовать `FOR UPDATE NOWAIT` для мгновенного отказа).

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Два уровня таймаутов: `@Transactional(timeout = 5)` и `lock_timeout = 3000`

```java
@Override
@Transactional(timeout = 5)
public Booking book(Long ticketId, String userId) {
    // ...
    ticket = ticketRepository.findByIdWithPessimisticLock(ticketId)
            .orElseThrow(() -> new EntityNotFoundException("Ticket not found: " + ticketId));
```

<details>
<summary>⏱️ <b>Показать разбор: границы действия таймаутов и математика очереди на 100 потоках</b></summary>

### Разница между двумя таймаутами
* **`@Transactional(timeout = 5)`** — лимит на **всю транзакцию целиком** (ожидание лока + выполнение запросов + коммит), проверяется Spring/JDBC при обращении к БД.
* **`lock_timeout = 3000` (3 секунды)** — ограничивает **только время ожидания в очереди** до момента захвата блокировки в `SELECT ... FOR UPDATE`, а не длительность всей транзакции!
    * Для **Потока №1 (лидера)** захват свободной строки занимает `0 мс`. После этого `lock_timeout` для него больше не действует — от зависаний внутри транзакции защищают `statement_timeout` и `idle_in_transaction_session_timeout` (настроенные в `application.yml`).
    * Для **ждущих потоков** при входе в `SELECT ... FOR UPDATE` запускается личный таймер на `3000 мс`.

### Эффект очереди при всплеске трафика (пример на 100 потоках)
Допустим, каждая транзакция выполняется за `50 мс`, и `100` потоков пришли одновременно:
* **Поток №1:** ждёт `0 мс` → работает `50 мс` → ✅ **Успех** (бронь создана).
* **Поток №2:** ждёт `50 мс` → работает `50 мс` → Штатный отказ (`IllegalStateException: Ticket is not available`).
* **Поток №60:** ждёт `59 * 50 = 2950 мс` (`< 3000 мс`) → успевает дождаться → Штатный отказ (`IllegalStateException`).
* **Потоки №61..100:** время в очереди превышает `3000 мс` → PostgreSQL обрывает запрос (`SQLState 55P03`), и срабатывает `catch (CannotAcquireLockException)`.

</details>

---

### Шаг 2. Перехват ошибок блокировки и специфика Spring 6

```java
} catch (CannotAcquireLockException ex) {
    long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs);
    log.error("Failed to acquire pessimistic lock (timeout or deadlock). ticketId={}, userId={}, waitMs={}",
            ticketId, userId, waitMs, ex);
    throw ex;
} catch (PessimisticLockingFailureException ex) {
    long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs);
    log.error("Pessimistic locking failure. ticketId={}, userId={}, waitMs={}",
            ticketId, userId, waitMs, ex);
    throw ex;
}
```

<details>
<summary>🚨 <b>Показать разбор: коды SQLState PostgreSQL (55P03 vs 40P01) и эволюция исключений в Spring 6</b></summary>

1. **Что изменилось в Spring 6:**
   Начиная со Spring Framework 6, класс `DeadlockLoserDataAccessException` объявлен `@Deprecated` в пользу единого `CannotAcquireLockException` (наследника `PessimisticLockingFailureException`).
2. **Как отличить Lock Timeout от Deadlock в логах:**
   Внутри `ex.getCause()` (`PSQLException`) PostgreSQL передаёт точный стандартный код `SQLState`:
    * **`55P03` (`lock_not_available`)** — поток прождал в очереди дольше `lock_timeout` (`3000 мс`) и был сброшен СУБД (в логах `waitMs >= 3000`).
    * **`40P01` (`deadlock_detected`)** — PostgreSQL обнаружил цикл взаимных блокировок и принудительно откатил текущую транзакцию (обычно `waitMs < 1000`).

</details>

---

### Шаг 3. Изменение состояния сущности (`Dirty Checking`) и диагностика долгих ожиданий

```java
if (lockWaitMs > 500) {
    log.warn("High pessimistic lock contention detected: long wait time. ticketId={}, userId={}, lockWaitMs={}",
            ticketId, userId, lockWaitMs);
}

if (ticket.getStatus() != TicketStatus.AVAILABLE) {
    throw new IllegalStateException("Ticket is not available");
}

ticket.setStatus(TicketStatus.RESERVED);
ticketRepository.save(ticket);
```

<details>
<summary>🩺 <b>Показать разбор: нужен ли здесь save(), почему lockWaitMs > 500 мс и как найти виновника в PostgreSQL</b></summary>

### 1. Нужен ли вызов `ticketRepository.save(ticket)`?
Технически — **нет**: сущность `ticket` загружена внутри открытой транзакции и находится в состоянии *Managed* (`Persistence Context` Hibernate). Механизм **Dirty Checking** сам обнаружит изменение поля `status` и выполнит `SQL UPDATE` при коммите. Вызов `save(ticket)` оставлен исключительно для явности и читаемости кода.

### 2. Почему `lockWaitMs` превышает 500 мс (ранний сигнал деградации)
В норме транзакция бронирования занимает `5–20 мс`. Если сработал `WARN` (`lockWaitMs > 500`), возможны 4 причины:
1. **Долгие операции внутри `@Transactional`:** транзакция-владелец лока делает внешние HTTP-вызовы (платёжный шлюз, отправка писем) до `COMMIT`.
2. **Эффект очереди при Flash Sale:** 30+ потоков одновременно атакуют один билет.
3. **Фоновые джобы без батчинга или забытые сессии:** например, разработчик открыл транзакцию в DBeaver/pgAdmin и не нажал `COMMIT`.
4. **Деградация I/O диска БД:** медленный сброс WAL-журнала или агрессивный `autovacuum`.

### 3. Как диагностировать блокировку в боевом PostgreSQL
* Посмотреть активные ожидания в системном представлении `pg_stat_activity` (фильтр по `wait_event_type = 'Lock'`) и вызвать функцию `pg_blocking_pids(pid)`, чтобы мгновенно увидеть PID и SQL-запрос процесса-блокировщика.
* Включить в `postgresql.conf` параметр `log_lock_waits = on` (при `deadlock_timeout = 1s`), чтобы сама СУБД логировала запросы, удерживающие блокировку дольше секунды.

</details>
