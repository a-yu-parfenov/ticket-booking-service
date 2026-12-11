# 💳 Code Walkthrough: `PaymentServiceIntegrationTest`

> **Исходный код:** [`PaymentServiceIntegrationTest.java`](../../../src/test/java/com/example/booking/PaymentServiceIntegrationTest.java)
> **Цель класса:** Комплексно проверить платежный контур (`PaymentService`) на реальных PostgreSQL и Redis: сквозной Happy Path, защиту от оплаты просроченной брони до запуска фоновой джобы, идемпотентный ретрай (`COMPLETED`), многопоточный двойной клик (10 потоков) и откат ключа в Redis при сбое транзакции.

---

## 🔍 1. Пошаговый разбор 5 тестовых сценариев

### Сценарий 1. Сквозной Happy Path (`Booking -> PAID`, `Ticket -> SOLD`, `Redis -> COMPLETED`)

```java
BookingResponseDto response = paymentService.payBooking(booking.getId(), idempotencyKey);

assertThat(updatedBooking.getStatus()).isEqualTo(BookingStatus.PAID);
assertThat(updatedTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
assertThat(redisTemplate.opsForValue().get("idempotency:payment:" + idempotencyKey))
        .isEqualTo("COMPLETED");
```

<details>
<summary>✅ <b>Показать разбор: проверка согласованности агрегата в PostgreSQL и финализация ключа в Redis</b></summary>

1. **Атомарная смена статусов всего агрегата:** внутри транзакции `TransactionTemplate` бронь переходит в `PAID`, а билет — в окончательный статус `SOLD` (после которого `BookingExpirationJob` никогда не вернёт место в продажу).
2. **Независимая верификация через БД:** мы проверяем не только DTO в памяти, но и делаем свежие `findById()` к PostgreSQL после коммита транзакции.
3. **Открытие Fast-Path в Redis:** статус `"PROCESSING"` перезаписывается на `"COMPLETED"` с TTL 24 часа для всех будущих ретраев с тем же `Idempotency-Key`.

</details>

---

### Сценарий 2. Ленивая проверка TTL в «сером окне» до запуска фоновой джобы (*Defense in Depth*)

```java
Booking expiredBooking = createTestBooking(OffsetDateTime.now(clock).minusSeconds(10));
String idempotencyKey = UUID.randomUUID().toString();

assertThatThrownBy(() -> paymentService.payBooking(expiredBooking.getId(), idempotencyKey))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("expired");

assertThat(redisTemplate.hasKey("idempotency:payment:" + idempotencyKey)).isFalse();
```

<details>
<summary>🛡️ <b>Показать разбор: почему нельзя доверять только статусу PENDING в БД и как откатывается Redis</b></summary>

1. **Проблема «серого окна»:** фоновая джоба `BookingExpirationJob` запускается периодически (раз в 60 секунд). Между моментом истечения `expiresAt` и запуском джобы статус брони в БД всё ещё `PENDING`.
2. **Синхронная проверка на критическом пути:** под пессимистичным локом `findByIdWithLock` сервис проверяет `booking.getExpiresAt().isBefore(OffsetDateTime.now(clock))` и отклоняет просроченный платёж даже без запуска джобы.
3. **Очистка ключа при откате:** при выбросе `IllegalStateException` срабатывает `catch`, который удаляет ключ `"PROCESSING"` из Redis (`hasKey == false`), чтобы не заблокировать последующие попытки клиента.

</details>

---

### Сценарий 3. Последовательный идемпотентный ретрай (`COMPLETED` → `JOIN FETCH` без транзакции)

```java
BookingResponseDto firstResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
BookingResponseDto secondResponse = paymentService.payBooking(booking.getId(), idempotencyKey);

assertThat(firstResponse.id()).isEqualTo(secondResponse.id());
assertThat(secondResponse.status()).isEqualTo(BookingStatus.PAID.name());
```

<details>
<summary>⚡ <b>Показать разбор: как этот тест страхует от LazyInitializationException на закрытой сессии</b></summary>

1. При повторном запросе Redis видит `"COMPLETED"` — `PaymentService` **не открывает транзакцию** и **не берёт блокировку `FOR UPDATE`**, а вызывает read-only метод `findByIdWithTicket(bookingId)`.
2. Поскольку тестовый метод не помечен `@Transactional`, вызов происходит на закрытом `Persistence Context` при `open-in-view: false`. Успешный маппинг `BookingResponseDto.from()` доказывает, что `JOIN FETCH b.ticket` корректно подгружает связанный билет за 1 SQL-запрос.

</details>

---

### Сценарий 4. Многопоточный двойной клик: 10 потоков с одним `Idempotency-Key`

```java
assertThat(successCount.get()).isGreaterThanOrEqualTo(1);
assertThat(successCount.get() + inProgressRejectCount.get()).isEqualTo(threads);
```

<details>
<summary>🌊 <b>Показать разбор: почему successCount >= 1 (а не строго == 1) и зачем ожидать через List&lt;Future&gt;</b></summary>

1. **Почему `successCount >= 1`, а не `== 1`:**
    * **Поток № 1 (лидер)** захватывает ключ (`SET ... "PROCESSING" NX` → `true`) и уходит в транзакцию PostgreSQL (`~5–15 мс`).
    * **Потоки № 2..8** (пришедшие *пока* идёт транзакция) видят `"PROCESSING"` и мгновенно получают отказ `IllegalStateException("Payment is already in progress")` (`inProgressRejectCount`), не трогая БД.
    * **Потоки № 9..10** (хвост пула, дошедший до Redis на 1–2 мс *позже* коммита лидера) видят уже статус `"COMPLETED"` и получают свой штатный идемпотентный ответ `200 OK` (`PAID`), увеличивая `successCount` (обычно до 2 или 3).
    * При этом пишущая транзакция в PostgreSQL выполняется строго **1 раз**, а сумма `successCount + inProgressRejectCount` всегда равна `10`.
2. **Преимущество `List<Future<?>>` над третьим `CountDownLatch`:**
   Вызов `future.get(10, TimeUnit.SECONDS)` в цикле автоматически пробросит наружу любое непредвиденное исключение (`ExecutionException`), если один из потоков упал с реальным багом, а не с ожидаемым `"already in progress"`.

</details>

---

### Сценарий 5. Самовосстановление: откат ключа при ошибке БД и повторная оплата тем же ключом

```java
assertThatThrownBy(() -> paymentService.payBooking(nonExistentBookingId, sharedIdempotencyKey))
        .isInstanceOf(EntityNotFoundException.class);

assertThat(redisTemplate.hasKey(redisKey)).isFalse();

Booking validBooking = createTestBooking(OffsetDateTime.now(clock).plusMinutes(5));
BookingResponseDto response = paymentService.payBooking(validBooking.getId(), sharedIdempotencyKey);
```

<details>
<summary>🔄 <b>Показать разбор: защита от «вечной» блокировки ключа идемпотентности при сбое</b></summary>

Если первая попытка оплаты упала (например, из-за задержки репликации или сбоя соединения с БД), ключ не должен оставаться в статусе `"PROCESSING"` на 24 часа. Тест проверяет оба этапа:
1. При `EntityNotFoundException` блок `catch` удаляет ключ из Redis (`hasKey == false`).
2. Повторный запрос клиента с **тем же самым `Idempotency-Key`** для валидной брони успешно проходит оплату и переводит ключ в `"COMPLETED"`.

</details>

