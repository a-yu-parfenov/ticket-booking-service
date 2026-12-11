# 🏎️ Code Walkthrough: `ConcurrencyBookingIntegrationTest`

> **Исходный код:** [`ConcurrencyBookingIntegrationTest.java`](../../../src/test/java/com/example/booking/ConcurrencyBookingIntegrationTest.java)
> **Цель класса:** Проверить ключевые инварианты системы под высокой конкуренцией (`@ParameterizedTest` для всех 3 стратегий бронирования, последовательные и параллельные ретраи оплаты с одним `Idempotency-Key`, а также базовый сценарий работы `BookingExpirationJob`).

---

## 🔍 1. Пошаговый разбор тестовых сценариев

### Сценарий 1. Гонка 20 потоков за 1 билет (`@ParameterizedTest` + 3 барьера `CountDownLatch`)

```java
@ParameterizedTest
@ValueSource(strings = {"optimisticStrategy", "pessimisticStrategy", "distributedLockStrategy"})
void shouldBookOnlyOneTicketWhen20ThreadsCompeteConcurrently(String strategyName) throws InterruptedException {
    // ...
    CountDownLatch readyLatch = new CountDownLatch(threadCount);
    CountDownLatch startLatch = new CountDownLatch(1);
    CountDownLatch doneLatch = new CountDownLatch(threadCount);
```

<details>
<summary>🔫 <b>Показать разбор: механика «стартового пистолета» (3 CountDownLatch) и размер пула HikariCP</b></summary>

1. **Зачем нужны 3 барьера `CountDownLatch` вместо простого цикла `executor.submit(...)`:**
   Если просто отправить 20 задач в пул в цикле `for`, первые потоки успеют захватить соединение и завершить транзакцию в PostgreSQL **до того**, как JVM создаст 15-й и 20-й потоки — вместо реальной гонки получится последовательное выполнение.
    * **`readyLatch (20)`:** главный поток ждёт (`readyLatch.await()`), пока все 20 рабочих потоков гарантированно создадутся и подойдут к линии старта.
    * **`startLatch (1)` («стартовый пистолет»):** все 20 потоков замирают на `startLatch.await()`. После `startLatch.countDown()` все 20 потоков просыпаются одновременно и в одну микросекунду атакуют `strategy.book()`.
    * **`doneLatch (20)`:** главный поток ждёт завершения всех 20 транзакций (с защитным таймаутом `15 секунд` на случай Deadlock).
2. **Взаимодействие 20 потоков с пулом `HikariCP` (размер по умолчанию = 10):**
   Для `pessimisticStrategy` первые 10 потоков занимают все коннекты пула и выстраиваются в очередь в БД, а остальные 10 ждут свободный коннект на уровне `HikariCP` (`connection-timeout`, по умолчанию 30 сек). Так как одна транзакция занимает миллисекунды, все 20 потоков штатно отрабатывают задолго до таймаута.
3. **Почему на классе теста нельзя вешать `@Transactional`:**
   Аннотация `@Transactional` на `@Test` открывает транзакцию только в основном потоке теста. Дочерние потоки из `ExecutorService` работают в своих отдельных транзакциях и не увидят незакоммиченные данные (`Event` и `Ticket`), созданные главным потоком.

</details>

---

### Сценарий 2. Последовательный идемпотентный ретрай оплаты (`SET NX` → `COMPLETED`)

```java
BookingResponseDto firstResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
assertEquals(BookingStatus.PAID.name(), firstResponse.status());

BookingResponseDto secondResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
assertEquals(firstResponse.id(), secondResponse.id());
assertEquals(BookingStatus.PAID.name(), secondResponse.status());
```

<details>
<summary>🔁 <b>Показать разбор: что проверяет последовательный ретрай (включая закрытый Persistence Context)</b></summary>

1. **Первый запрос:** Redis атомарно устанавливает `"PROCESSING"` (`SET NX EX 86400`), PostgreSQL переводит бронь в `PAID`, а билет в `SOLD`, после чего в Redis записывается `"COMPLETED"`.
2. **Повторный запрос с тем же ключом:** Redis возвращает `false` на `setIfAbsent`, сервис видит `"COMPLETED"` и **не открывает транзакцию**, а выполняет лёгкий read-only запрос `findByIdWithTicket` (с `JOIN FETCH`).
3. **Проверка защиты от `LazyInitializationException`:** поскольку на тестовом методе нет `@Transactional`, повторный запрос выполняется при закрытой Hibernate-сессии — тест гарантирует, что маппинг `BookingResponseDto.from(...)` не падает при обращении к `booking.getTicket()`.

</details>

---

### Сценарий 3. Детерминированная гонка двух потоков со `@SpyBean` (`PROCESSING`)

```java
doAnswer(invocation -> {
    inTransactionLatch.countDown(); // Ключ в Redis уже в статусе PROCESSING!
    boolean released = releaseFirstThreadLatch.await(10, TimeUnit.SECONDS);
    assertTrue(released, "Таймаут ожидания освобождения первого потока");
    return invocation.callRealMethod();
}).when(transactionTemplate).execute(any());
```

<details>
<summary>🕵️ <b>Показать разбор: как убрать Flaky-эффект и почему важно вызывать reset(transactionTemplate) в finally</b></summary>

1. **Зачем здесь `@SpyBean` на `TransactionTemplate`:**
   Локальная транзакция в Testcontainers выполняется за ~5–15 мс. Без координации первый поток может успеть записать `"COMPLETED"` раньше, чем второй дойдёт до Redis.
    * Поток №1 записывает в Redis `"PROCESSING"`, входит в `transactionTemplate.execute(...)`, сигнализирует главному потоку (`inTransactionLatch.countDown()`) и замирает на `releaseFirstThreadLatch`.
    * Пока Поток №1 гарантированно удерживает статус `"PROCESSING"` в Redis, Поток №2 с тем же ключом мгновенно отсекается исключением `IllegalStateException("Payment is already in progress")`, даже не доходя до PostgreSQL.
2. **Зачем вызывать `reset(transactionTemplate)` в блоке `finally`:**
   Поскольку `ApplicationContext` общий для всех тестовых методов класса, без сброса шпиона заморозка `transactionTemplate.execute()` затронула бы все последующие тесты в этом классе.
3. **Важный нюанс:** данный тест сработает корректно только потому, что Поток №2 отсекается до входа в `transactionTemplate`. Если бы второй поток тоже доходил до `TransactionTemplate`, он бы застрял на том же `releaseFirstThreadLatch` (для заморозки строго первого вызова используют `AtomicBoolean`).

</details>

---

### Сценарий 4. Честная гонка двух потоков без моков (Black-Box тест на двойной клик)

```java
assertEquals(1, successResponses.size(), "Ровно один поток должен успешно завершить оплату");
assertEquals(1, errors.size(), "Второй поток должен получить отказ, так как оплата уже идёт");
assertEquals("Payment is already in progress", errors.get(0).getMessage());
```

<details>
<summary>🥊 <b>Показать разбор: зачем нужен Black-Box тест в дополнение к тесту со @SpyBean</b></summary>

* **Тест со `@SpyBean` (White-Box)** даёт 100% детерминизм попадания в ветку `"PROCESSING"`, но завязан на внутреннюю деталь реализации (`TransactionTemplate`).
* **Тест без моков (Black-Box)** проверяет реальную тайминговую физику системы: атомарный `SET NX` в Redis занимает `~0.2 мс`, а транзакция в PostgreSQL — `~5–15 мс`. Потокобезопасные списки `Collections.synchronizedList(...)` позволяют корректно собрать результаты независимо от того, какой из двух потоков (№0 или №1) первым дошёл до ядра Redis.

</details>

---

### Сценарий 5. Проверка фоновой очистки `BookingExpirationJob` и `clearAutomatically = true`

```java
bookingExpirationJob.cleanupExpiredBookings();

Booking updatedExpiredBooking = bookingRepository.findById(expiredBooking.getId()).orElseThrow();
Ticket updatedExpiredTicket = ticketRepository.findById(expiredTicket.getId()).orElseThrow();
assertEquals(BookingStatus.EXPIRED, updatedExpiredBooking.getStatus());
assertEquals(TicketStatus.AVAILABLE, updatedExpiredTicket.getStatus());
```

<details>
<summary>🧹 <b>Показать разбор: прямой вызов @Scheduled метода и роль clearAutomatically = true</b></summary>

1. **Прямой вызов вместо `Thread.sleep(60_000)`:**
   Вызов `bookingExpirationJob.cleanupExpiredBookings()` напрямую как обычного Java-метода делает тест мгновенным и нечувствительным к задержкам планировщика в CI.
2. **Почему `findById()` видит изменения после нативного CTE:**
   До запуска джобы сущности `expiredBooking` и `expiredTicket` были сохранены в этом же тесте. Благодаря `@Modifying(clearAutomatically = true)` на методе `releaseExpiredBookingsBatch` Hibernate очищает кэш первого уровня после нативного `UPDATE`, и последующие `findById()` считывают свежие статусы из PostgreSQL.

</details>
