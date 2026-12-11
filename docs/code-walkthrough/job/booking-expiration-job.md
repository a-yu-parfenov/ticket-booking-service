# 🧹 Code Walkthrough: `BookingExpirationJob`

> **Исходный код:** [`BookingExpirationJob.java`](../../../src/main/java/com/example/booking/job/BookingExpirationJob.java)
> **Цель класса:** Периодически (`@Scheduled(fixedDelay = 60_000)`) освобождать билеты по просроченным броням (`expires_at < now()`), масштабируясь горизонтально на **N инстансов без внешних координаторов** (ShedLock/Quartz) и не перегружая БД и JVM при пиковых очередях.

---

## 🏗️ 1. Архитектурный обзор: эволюция от ORM-цикла с N+1 к кластерному CTE-батчингу

```text
Под #1 (@Scheduled) ──► Батч 1 (строки 1..100)   ──► CTE: UPDATE bookings + UPDATE tickets ──► COMMIT
Под #2 (@Scheduled) ──► Батч 1 (строки 101..200) ──► SKIP LOCKED пропускает 1..100!       ──► COMMIT
```

<details>
<summary>📈 <b>Показать разбор: 3 ступени эволюции решения (от N+1 к эталонному многобатчевому CTE)</b></summary>

### Ступень 1 (Антипаттерн): Наивный ORM-цикл с `FOR UPDATE SKIP LOCKED`
```java
// ❌ Плохо: 1 запрос SELECT + 100 запросов SELECT tickets (N+1) + 200 UPDATE = 301 SQL-запрос на батч!
List<Booking> expired = bookingRepository.findExpiredBookingsForUpdate(OffsetDateTime.now(), 100);
for (Booking booking : expired) {
    booking.setStatus(BookingStatus.EXPIRED);
    Ticket ticket = booking.getTicket(); // Нативный SQL не поддерживает JOIN FETCH -> N+1!
    ticket.setStatus(TicketStatus.AVAILABLE);
}
```
* **Проблема:** Нативный запрос с `FOR UPDATE SKIP LOCKED` не умеет делать `JOIN FETCH`. Обращение к `booking.getTicket()` в цикле порождает **100 отдельных `SELECT`-запросов**, тащит 200 сущностей в `Persistence Context` и генерирует сотни отдельных `UPDATE`.

### Ступень 2 (Улучшение, но с риском отставания): Одиночный PostgreSQL CTE-батч
```java
// ⚠️ Лучше (1 SQL-запрос, 0 сущностей в JVM), но при всплеске на 2000 броней очистка займёт 20 минут!
int releasedCount = bookingRepository.releaseExpiredBookingsBatch(OffsetDateTime.now(clock), 100);
```
* **Проблема:** При `fixedDelay = 60_000` и `LIMIT 100` джоба освобождает максимум 100 билетов в минуту. После массовой распродажи, где не оплатили 2 000 броней, возврат билетов в продажу растянулся бы на 20 минут.

### Ступень 3 (Текущая эталонная реализация): Многобатчевый цикл с `MAX_BATCHES` и `TIME_BUDGET`
* Внутри одного запуска джоба крутится цикл `do-while`, вызывающий `expirationBatchService.releaseNextBatch(100)` — каждый батч выполняется в **своей короткой транзакции** за **1 SQL-запрос (PostgreSQL CTE)** с **0 загруженных сущностей в JVM**.
* Предохранители `MAX_BATCHES_PER_RUN = 20` и `TIME_BUDGET_SECONDS = 10L` не дают джобе монополизировать ресурсы при аномально огромной очереди.

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Кластерная координация без ShedLock и частичный индекс PostgreSQL

```java
@Scheduled(fixedDelay = 60_000)
public void cleanupExpiredBookings() {
```

<details>
<summary>🌐 <b>Показать разбор: как работает FOR UPDATE SKIP LOCKED в кластере, partial index и fixedDelay vs fixedRate</b></summary>

1. **Горизонтальное масштабирование средствами PostgreSQL (`FOR UPDATE SKIP LOCKED`):**
    * **Под #1** захватывает первые 100 просроченных строк и вешает на них строчные блокировки.
    * **Под #2**, запустившийся в ту же миллисекунду, не встаёт в очередь ожидания и не падает, а **мгновенно пропускает заблокированные строки** (`SKIP LOCKED`) и забирает строки со `101`-й по `200`-ю.
    * Внешние распределённые блокировки вроде ShedLock или Quartz не требуются.
2. **Частичный индекс (`Partial Index`) в PostgreSQL:**
   В миграциях Liquibase создан индекс `idx_bookings_pending_expires_at ON bookings(expires_at) WHERE status = 'PENDING'`. Он не индексирует миллионы исторических записей (`PAID` / `EXPIRED`), оставаясь крошечным в оперативной памяти и исключая тяжёлый `Seq Scan`.
3. **Почему `fixedDelay = 60_000`, а не `fixedRate`:**
    * `fixedDelay` отсчитывает 60 секунд **после завершения** предыдущего запуска — задачи одного пода никогда не наслоятся друг на друга, даже если очистка затянется.
    * `fixedRate` запускает задачу строго по расписанию и при задержках может создать очередь конкурирующих запусков внутри одного инстанса.
4. **Стык с `PaymentService` (Защита от Deadlock):**
   В CTE-запросе джоба сначала обновляет `bookings` (`RETURNING ticket_id`), а затем `tickets`. В `PaymentService` транзакция блокирует `bookings` (`FOR UPDATE`) и затем обновляет `tickets` — порядок блокировки таблиц совпадает, а `SKIP LOCKED` заставляет джобу просто пропустить бронь, которая прямо сейчас оплачивается.

</details>

---

### Шаг 2. Цикл `do-while` и двойной предохранитель (`MAX_BATCHES` + `TIME_BUDGET`)

```java
int totalReleased = 0;
int batchCount = 0;
long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIME_BUDGET_SECONDS);

try {
    int batchReleased;
    do {
        batchReleased = expirationBatchService.releaseNextBatch(BATCH_SIZE);
        totalReleased += batchReleased;
        batchCount++;

        if (batchCount >= MAX_BATCHES_PER_RUN || System.nanoTime() > deadlineNanos) {
            log.warn("Cleanup batch limit or time budget reached. totalReleased={}, batches={}",
                    totalReleased, batchCount);
            break;
        }
    } while (batchReleased == BATCH_SIZE);
```

<details>
<summary>🛡️ <b>Показать разбор: зачем нужны ограничители батчей, бюджета времени и монотонное System.nanoTime()</b></summary>

1. **Условие продолжения `while (batchReleased == BATCH_SIZE)`:**
   Если батч вернул `100` записей (как в тесте `BookingExpirationBatchIntegrationTest` на `250` броней: `100 + 100 + 50`), значит в БД, скорее всего, ещё остались просроченные брони — идём на следующую итерацию. Как только вернулось меньше `100` (например, `50` или `0`), очередь пуста и цикл завершается.
2. **Двойной предохранитель (`MAX_BATCHES_PER_RUN = 20` и `TIME_BUDGET_SECONDS = 10L`):**
    * За один запуск джоба обработает максимум `20 * 100 = 2 000` броней или проработает не дольше `10 секунд`.
    * Это гарантирует, что фоновая очистка не создаст чрезмерную нагрузку на WAL/CPU базы данных в пик пользовательского трафика и не заблокирует поток планировщика надолго.
3. **Почему для дедлайна используется `System.nanoTime()`:**
   `System.nanoTime()` — монотонный таймер JVM, который не зависит от корректировки системных часов (NTP) и идеально подходит для измерения интервалов времени.

</details>
