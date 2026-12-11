# ⚡ Code Walkthrough: `OptimisticBookingStrategy`

> **Исходный код:** [`OptimisticBookingStrategy.java`](../../../../src/main/java/com/example/booking/service/strategy/OptimisticBookingStrategy.java)
> **Цель класса:** Защитить бронирование билета от потери обновлений (*Lost Update*) без удержания блокировок строк в БД при чтении — за счёт версионирования строк (`@Version`), принудительного сброса SQL (`saveAndFlush`) и умных повторных попыток с разбросом задержек (`@Retryable` + Jitter).

---

## 🏗️ 1. Архитектурный обзор: как работает Optimistic Locking под капотом

```text
Поток А: [SELECT version=0] ──► [saveAndFlush: UPDATE ... WHERE version=0] ──► ✅ 1 row updated (version=1) ──► [INSERT Booking + COMMIT]
Поток Б: [SELECT version=0] ──► [saveAndFlush: UPDATE ... WHERE version=0] ──► ❌ 0 rows updated ──► ROLLBACK ──► Jitter (30..60 мс) ──► Повтор (видит RESERVED)
```

<details>
<summary>🧠 <b>Показать разбор: SQL-запросы Hibernate, порядок AOP-прокси и подводные камни</b></summary>

### 1. Какую проблему решаем
Защита от гонки данных (*Lost Update*) **без удержания блокировок в PostgreSQL на этапе чтения**. Вместо того чтобы выстраивать потоки в очередь (как `SELECT ... FOR UPDATE`), мы предполагаем, что конфликт маловероятен, но перед сохранением проверяем, что запись не изменилась с момента чтения.

### 2. Фактические SQL-запросы Hibernate (`@Version`)
1. **Чтение без блокировок:**
   ```sql
   SELECT id, event_id, price, seat_number, status, version FROM tickets WHERE id = 1;
   ```
   *(Поток А и Поток Б оба считывают `status = 'AVAILABLE'` и `version = 0`).*
2. **Атомарная проверка и обновление (`Dirty Checking`):**
   Поле `version` в сущности `Ticket` помечено `jakarta.persistence.Version`. Для PostgreSQL это обычное число `BIGINT` — всю магию генерации SQL берёт на себя Hibernate, сравнивая сущность со снимком из `Persistence Context`:
   ```sql
   UPDATE tickets SET status = 'RESERVED', version = 1 WHERE id = 1 AND version = 0;
   ```
3. **Реакция БД и JDBC:**
    * **Поток А** первым выполняет `UPDATE` → PostgreSQL возвращает `1 row updated` (Hibernate обновляет `version = 1` в памяти).
    * **Поток Б** выполняет свой `UPDATE` с `WHERE version = 0` → PostgreSQL возвращает `0 rows updated` (так как в БД уже `version = 1`).
    * Hibernate видит `0` обновлённых строк и выбрасывает `StaleObjectStateException`, который Spring транслирует в `ObjectOptimisticLockingFailureException`.

### 3. Связка Spring AOP: порядок `@Retryable` → `@Transactional`
В `AppConfig` мы явно задали `@EnableRetry(order = Ordered.LOWEST_PRECEDENCE - 1)`, чтобы прокси ретраев находился **снаружи** транзакционного прокси (`Ordered.LOWEST_PRECEDENCE`):
* При выбросе `ObjectOptimisticLockingFailureException` внутренняя транзакция полностью откатывается (`ROLLBACK`), а кэш первого уровня Hibernate (`Persistence Context`) уничтожается.
* Следующая попытка открывает **новую чистую транзакцию** и считывает актуальное состояние билета из БД.

### 4. Подводные камни и ограничения
* **Livelock / Деградация CPU при экстремальной конкуренции:** если 1000 потоков одновременно атакуют 1 билет, 999 потоков будут крутить ретраи и нагружать БД/CPU. Для горячих распродаж лучше подходят `PessimisticBookingStrategy` или `DistributedLockBookingStrategy`.
* **Self-invocation trap:** вызов `@Retryable` или `@Transactional` метода из другого метода этого же класса через `this.book(...)` пройдёт мимо Spring Proxy — ретраи и транзакция не сработают.

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Настройка `@Retryable`, Jitter и защита от «громового стада»

```java
@Override
@Retryable(
        retryFor = ObjectOptimisticLockingFailureException.class,
        maxAttempts = 4,
        backoff = @Backoff(delay = 30, multiplier = 2, random = true)
)
@Transactional
public Booking book(Long ticketId, String userId) {
```

<details>
<summary>🌊 <b>Показать разбор: зачем нужен random = true (Jitter) и как считаются задержки</b></summary>

1. **Проблема синхронизированных волн (*Thundering Herd*):**
   Допустим, 50 потоков одновременно попытались купить последний билет. Поток № 1 победил, а остальные 49 получили `ObjectOptimisticLockingFailureException`.
   Без случайного разброса (`random = false`) все 49 потоков заснули бы ровно на `30 мс`, проснулись бы в одну и ту же миллисекунду и снова ударили бы в PostgreSQL единой волной.
2. **Как работает `random = true` (Jitter):**
   Spring Retry выбирает случайную задержку в диапазоне `[delay, delay * multiplier)`:
    * перед 2-й попыткой: **30–60 мс**;
    * перед 3-й попыткой: **60–120 мс**;
    * перед 4-й попыткой: **120–240 мс**.
      Потоки «размазываются» во времени и перестают наступать друг другу на пятки.

</details>

---

### Шаг 2. Принудительный сброс изменений (`saveAndFlush`)

```java
ticket.setStatus(TicketStatus.RESERVED);
ticketRepository.saveAndFlush(ticket);

Booking booking = Booking.builder()
        .ticket(ticket)
        .userId(userId)
        .status(BookingStatus.PENDING)
        .createdAt(OffsetDateTime.now(clock))
        .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
        .build();

Booking savedBooking = bookingRepository.save(booking);
```

<details>
<summary>💾 <b>Показать разбор: почему здесь критически важен saveAndFlush(ticket), а не обычный save()</b></summary>

1. **Отложенный `UPDATE` в Hibernate:**
   Без `saveAndFlush()` Hibernate откладывает отправку `SQL UPDATE` до момента `COMMIT`, который происходит уже **после** выхода из тела метода `book()` (внутри `TransactionInterceptor`).
2. **Ловушка `GenerationType.IDENTITY` у сущности `Booking`:**
   У таблицы `bookings` первичный ключ генерируется через `BIGSERIAL` / `IDENTITY`. В Hibernate стратегия `GenerationType.IDENTITY` **вынуждает выполнять `INSERT INTO bookings` немедленно** при вызове `bookingRepository.save(booking)`, чтобы сразу получить сгенерированный `id` из БД.
3. **Что произошло бы без `saveAndFlush(ticket)`:**
   При каждом конфликте версий PostgreSQL сначала выполнял бы лишний `INSERT INTO bookings`, засорял бы WAL-журнал, безвозвратно тратил значения `SEQUENCE`, а затем откатывал бы всё это при провале `UPDATE tickets ... WHERE version = ?`.
   Вызов `saveAndFlush(ticket)` немедленно отправляет `UPDATE` в БД и **отсекает проигравшие потоки до создания и вставки `Booking`**.

</details>

---

### Шаг 3. Наблюдаемость (`RetryContext`), логирование и `@Recover`

```java
RetryContext retryContext = RetrySynchronizationManager.getContext();
int attempt = (retryContext != null) ? retryContext.getRetryCount() + 1 : 1;

if (attempt > 1) {
    log.warn("Optimistic lock conflict: retrying booking. ticketId={}, userId={}, attempt={}",
            ticketId, userId, attempt);
}
```

```java
@Recover
public Booking recoverFromOptimisticLock(ObjectOptimisticLockingFailureException ex, Long ticketId, String userId) {
    log.error("Booking failed after max retry attempts due to high contention. ticketId={}, userId={}",
            ticketId, userId, ex);
    throw ex;
}
```

<details>
<summary>📊 <b>Показать разбор: культура логирования под нагрузкой и контракт метода @Recover</b></summary>

1. **Разделение уровней логирования:**
    * **`INFO`** — штатные бизнес-события (бронь оформлена или билет уже занят).
    * **`WARN`** — конкурентный ретрай (`attempt > 1`). Важно: мы намеренно **не пишем Stack Trace** на каждой повторной попытке, чтобы при пике трафика не забить диск гигабайтами однотипных логов.
    * **`ERROR` (в `@Recover`)** — пишется строго один раз вместе со Stack Trace, когда все 4 попытки исчерпаны и клиенту уходит отказ (`409 Conflict`).
2. **Структурированный формат (`key=value`):**
   Запись вида `ticketId={}, userId={}, attempt={}` позволяет системам сбора логов (Loki, ELK, VictoriaLogs) автоматически парсить поля и строить фильтры без сложных регулярных выражений.
3. **Контракт `@Recover` в Spring Retry:**
   Чтобы Spring Retry нашёл fallback-метод при исчерпании попыток, его возвращаемый тип (`Booking`) и аргументы (`Long ticketId, String userId`) должны строго совпадать с `@Retryable`-методом, а первым параметром должно идти перехватываемое исключение (`ObjectOptimisticLockingFailureException`).

</details>
