# 🔐 Code Walkthrough: `DistributedLockBookingStrategy`

> **Исходный код:** [`DistributedLockBookingStrategy.java`](../../src/main/java/com/example/booking/service/strategy/DistributedLockBookingStrategy.java)
> **Цель класса:** Гарантировать строго 1 успешную бронь при конкурентных запросах во всём распределённом кластере приложений **до** обращения к PostgreSQL, используя Redis (`Redisson RLock`) и программные транзакции (`TransactionTemplate`).

---

## 🏗️ 1. Архитектурный обзор: зачем это нужно и где подводные камни

```text
Поток А: [1. Захват RLock] ──► [2. BEGIN TX ──► SQL ──► COMMIT TX] ──► [3. unlock() в Redis]
                                                                               │
Поток Б: [.... спит на Pub/Sub семафоре ....] ◄───────────(пробуждение)─────────┘
                                               └──► [Захват RLock] ──► [Читает УЖЕ закоммиченные данные]
```

<details>
<summary>🧠 <b>Показать разбор: какую проблему решаем и какие есть риски в распределённых системах</b></summary>

### 1. Какую проблему решаем
Синхронизация доступа к разделяемому ресурсу (билету) на уровне всего распределённого кластера приложений **до** открытия транзакции в базе данных. Это критически важно, когда:
* **Нужна разгрузка БД:** отсекаем 99% конкурирующих запросов в быстром in-memory Redis и не занимаем соединения из пула `HikariCP`, пока потоки ждут очереди.
* **Затронуты внешние системы:** операция включает вызов платёжного шлюза, API стороннего провайдера или несколько шардов БД, где `SELECT ... FOR UPDATE` бессилен.

### 2. Подводные камни (CAP / Split-Brain и STW GC)
* **Асинхронная репликация в Redis:** если Master-узел Redis упадёт сразу после выдачи лока Потоку А, не успев реплицировать ключ на Replica-узел, новый Master может выдать этот же лок Потоку Б (для строгой CP-консистентности используют Redlock или ZooKeeper / etcd).
* **Длинная пауза сборки мусора (Stop-The-World GC > 30 сек):** во время STW-паузы замирают *все* потоки JVM, включая фоновый Watchdog. Ключ в Redis протухнет, лок заберёт Поток Б, а проснувшийся Поток А продолжит писать в БД без активного лока.
* **Defense in Depth (Двойная защита в БД):** в нашей схеме PostgreSQL есть две линии обороны, которые спасут данные даже при сбое Redis:
    1. Оптимистичная блокировка (`@Version`) на сущности `Ticket` выбросит `ObjectOptimisticLockingFailureException`.
    2. Частичный уникальный индекс `uk_bookings_active_ticket` (`WHERE status IN ('PENDING', 'PAID')`) физически не даст вставить вторую активную бронь.

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Создание дескриптора блокировки

```java
String lockKey = "lock:ticket:" + ticketId;
RLock lock = redissonClient.getLock(lockKey);
```

<details>
<summary>⚙️ <b>Показать разбор: что происходит в памяти JVM и как устроен ключ в Redis</b></summary>

1. **Никаких сетевых запросов:** вызов `getLock(lockKey)` создаёт только легковесный локальный прокси-объект над именем ключа `"lock:ticket:1"` и сетевым движком Redisson (`CommandAsyncExecutor`). Единственным источником правды остаётся сам Redis.
2. **Структура HASH в Redis:** при последующем захвате в Redis создаётся не обычная строка, а **Hash**:
    * **Field (поле):** `<UUID_инстанса_Redisson>:<ID_потока_Java>` (например, `8f14e45f-...:42`).
    * **Value (значение):** счётчик входов (по умолчанию `1`).
3. **Зачем нужен Hash:** это делает блокировку **Reentrant** (повторно входимой тем же потоком) и защищённой — чужой поток или сервер не сможет случайно снять ваш лок вызовом `unlock()`.

</details>

---

### Шаг 2. Захват лока (`tryLock`), Pub/Sub и механизм Watchdog

```java
boolean acquired = lock.tryLock(5, TimeUnit.SECONDS);
if (!acquired) {
    throw new IllegalStateException("Could not acquire lock for ticket: " + ticketId);
}
```

<details>
<summary>🐕 <b>Показать разбор: Lua-скрипты, ожидание через Pub/Sub и Watchdog (Сторожевой пёс)</b></summary>

#### Параметры вызова
* `waitTime = 5 секунд` — сколько максимум поток готов ждать в очереди.
* `leaseTime` **не указан** — это автоматически включает фоновый **Watchdog** (TTL = 30 сек с автопродлением). *(Если передать явный `leaseTime`, например `tryLock(5, 10, SECONDS)`, Watchdog отключится, и ключ сгорит ровно через 10 секунд даже при работающей транзакции).*

#### Что происходит под капотом по шагам:
1. **Атомарный захват (Lua-скрипт `EVAL`):** Redis выполняет Lua-скрипты строго в один поток без прерываний. Если ключа нет — создаёт Hash, ставит `PEXPIRE 30000` мс и возвращает `nil` (`true`). Если занят — возвращает оставшийся TTL (`pttl`).
2. **Умное ожидание через Pub/Sub (без Spin-Lock):** поток не крутит цикл `while` и не грузит CPU/сеть. Redisson подписывается на канал `redisson_lock__channel:{lock:ticket:1}` и паркует Java-поток на локальном `Semaphore.tryAcquire(...)`. При вызове `unlock()` соседним потоком сообщение в канале мгновенно будит ждущих.
3. **Watchdog на базе Netty `HashedWheelTimer`:** каждые `lockWatchdogTimeout / 3` (по умолчанию `30 / 3 = 10 секунд`) фоновый поток Netty проверяет через Lua-скрипт, что ключ всё ещё принадлежит нашему `<UUID>:<threadId>`, и продлевает его TTL ещё на 30 секунд. Если сервер упадёт (`OOM` / `kill -9`), Watchdog остановится и через 30 секунд ключ сам удалится — вечного Deadlock не будет.

</details>

---

### Шаг 3. Программная транзакция внутри блокировки

```java
Booking savedBooking = transactionTemplate.execute(status -> {
    Ticket ticket = ticketRepository.findById(ticketId)
            .orElseThrow(() -> new EntityNotFoundException("Ticket not found: " + ticketId));

    if (ticket.getStatus() != TicketStatus.AVAILABLE) {
        throw new IllegalStateException("Ticket is not available");
    }

    ticket.setStatus(TicketStatus.RESERVED);
    ticketRepository.save(ticket);

    Booking booking = Booking.builder()
            .ticket(ticket)
            .userId(userId)
            .status(BookingStatus.PENDING)
            .createdAt(OffsetDateTime.now(clock))
            .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
            .build();

    return bookingRepository.save(booking);
});
```

<details>
<summary>⚠️ <b>Показать разбор: главная ловушка на собеседовании (почему TransactionTemplate, а не @Transactional)</b></summary>

Если повесить декларативную аннотацию `@Transactional` на весь метод `book()`, а внутри вызвать `lock.tryLock()` и `lock.unlock()` в блоке `finally`:
1. Поток А дойдёт до `finally` и **снимет лок в Redis ДО того**, как внешний `TransactionInterceptor` выполнит `COMMIT` в PostgreSQL.
2. Поток Б в этот миллисекундный зазор захватит лок, прочитает из БД **старые незакоммиченные данные** (`status = 'AVAILABLE'`) и создаст вторую бронь на тот же билет.

Использование `TransactionTemplate` гарантирует строгий порядок: **сначала `COMMIT` в PostgreSQL, и только затем `unlock()` в Redis**.

</details>

---

### Шаг 4. Обработка исключений (`InterruptedException` и `RedisException`)

```java
} catch (InterruptedException e) {
    Thread.currentThread().interrupt();
    throw new IllegalStateException("Thread interrupted while acquiring lock", e);
} catch (RedisException e) {
    log.error("Redis infrastructure error during distributed locking. lockKey={}, ticketId={}, userId={}, waitMs={}",
            lockKey, ticketId, userId, waitMs, e);
    throw e;
}
```

<details>
<summary>🛡️ <b>Показать разбор: восстановление флага прерывания и отказоустойчивость Redis</b></summary>

1. **Зачем вызывать `Thread.currentThread().interrupt()`:**
    * При выбросе `InterruptedException` (например, во время Graceful Shutdown сервера) JVM **автоматически сбрасывает** внутренний флаг прерывания потока (`isInterrupted()` снова становится `false`).
    * Поскольку мы оборачиваем проверяемое исключение в непроверяемое `IllegalStateException`, вызов `interrupt()` заново взводит флаг, чтобы вышестоящий пул потоков (Tomcat / Spring) знал, что поток был прерван.
2. **Зачем отдельно ловить `RedisException`:**
    * Это сигнал о сбое инфраструктуры (таймаут сети, failover реплики в `READONLY`, переполнение памяти `OOM`), а не о занятом билете.
    * **Паттерн Graceful Degradation / Fallback:** в высоконагруженных системах при перехвате `RedisException` можно либо вернуть `503 Service Unavailable`, либо автоматически переключиться на резервную стратегию на уровне БД (`Optimistic` или `Pessimistic`), чтобы продажи не встали.

</details>

---

### Шаг 5. Безопасное освобождение блокировки в `finally`

```java
} finally {
    if (lock.isHeldByCurrentThread()) {
        try {
            lock.unlock();
        } catch (Exception e) {
            log.error("Failed to release distributed lock cleanly. lockKey={}, ticketId={}, userId={}",
                    lockKey, ticketId, userId, e);
        }
    }
}
```

<details>
<summary>🔒 <b>Показать разбор: локальная проверка владения, Lua-скрипт unlock и защита от перезаписи return</b></summary>

1. **Как работает `lock.isHeldByCurrentThread()`:**
    * В `finally` поток попадает даже если `tryLock()` вернул `false` или выбросил исключение. Вызов `unlock()` без владения выбросит `IllegalMonitorStateException`.
    * Под капотом `isHeldByCurrentThread()` — это **быстрая локальная проверка в памяти JVM** (проверяет внутреннюю карту блокировок клиента Redisson без лишнего сетевого запроса).
2. **Почему `unlock()` — это Lua-скрипт, а не обычный `DEL`:**
    * Если лок протух из-за GC-паузы и его забрал Поток Б, простой `DEL` от Потока А удалил бы чужую блокировку.
    * Lua-скрипт проверяет владельца (`HEXISTS`), уменьшает счётчик входов (`HINCRBY ... -1`), при достижении `0` удаляет ключ (`DEL`), публикует сообщение в Pub/Sub канал и останавливает фоновый таймер Watchdog в JVM.
3. **Зачем внутренний try-catch вокруг `unlock()`:**
    * К моменту входа в `finally` транзакция в PostgreSQL уже закоммичена. Если в эту миллисекунду моргнёт сеть до Redis или ключ успел истечь по TTL, неперехваченное исключение из `finally` затрёт успешный `return savedBooking` и отдаст пользователю ошибку 500, хотя билет на самом деле уже забронирован.

</details>