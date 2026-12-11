# 💳 Code Walkthrough: `PaymentService`

> **Исходный код:** [`PaymentService.java`](../../../src/main/java/com/example/booking/service/PaymentService.java)
> **Цель класса:** Обеспечить строгую **идемпотентность оплаты** (защиту от двойного списания при ретраях шлюза или двойном клике) с помощью атомарного `SET NX` в Redis и безопасно развести транзакцию оплаты с фоновой джобой отмены броней (`BookingExpirationJob`).

---

## 🏗️ 1. Архитектурный обзор: двухуровневая идемпотентность и стык с фоновой джобой

```text
Запрос 1 (Key=ABC): [SET NX "PROCESSING"] ──► true ──► [BEGIN TX -> FOR UPDATE -> PAID/SOLD -> COMMIT] ──► [SET "COMPLETED"]
Запрос 2 (Key=ABC, параллельно): [SET NX] ──► false ──► Видит "PROCESSING" ──► ❌ 409 Conflict (БД не трогаем!)
Запрос 3 (Key=ABC, ретрай позже): [SET NX] ──► false ──► Видит "COMPLETED"  ──► ✅ 200 OK (JOIN FETCH без блокировки)
```

<details>
<summary>🧠 <b>Показать разбор: какую проблему решаем, защита от сбоев Redis и альтернативы</b></summary>

### 1. Какую проблему решаем
* **Защита от повторного списания (Idempotency):** при сетевых таймаутах, автоматических ретраях платёжного шлюза или двойном клике пользователя по кнопке «Оплатить» система должна провести оплату строго **1 раз**.
* **Ленивая проверка TTL брони:** мы не доверяем фоновой джобе `BookingExpirationJob` на 100%. Если срок брони (`expires_at`) уже истёк секунду назад, а `@Scheduled` джоба ещё не успела запуститься, оплата всё равно должна быть отклонена на критическом пути.

### 2. Defense in Depth (Защита при падении Redis после коммита БД)
Что произойдёт, если PostgreSQL уже закоммитил оплату (`PAID`), а в следующую миллисекунду Redis отвалился по таймауту при записи `"COMPLETED"`?
1. Блок `catch` удалит ключ из Redis (`DEL`), чтобы не заблокировать клиента.
2. При повторном запросе клиента запрос снова дойдёт до PostgreSQL, но проверка `if (booking.getStatus() == BookingStatus.PAID) return booking;` внутри транзакции спасёт от повторной обработки и вернёт актуальный результат.
3. *Альтернатива для строгих финтех-систем:* хранить таблицу `idempotency_keys` прямо в той же PostgreSQL и записывать ключ в рамках **одной локальной ACID-транзакции** вместе с обновлением брони.

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Атомарный захват ключа в Redis (`SET NX EX`) и ветка дубликатов

```java
String redisKey = "idempotency:payment:" + idempotencyKey;

Boolean isNewRequest = redisTemplate.opsForValue()
        .setIfAbsent(redisKey, "PROCESSING", Duration.ofHours(24));

if (Boolean.FALSE.equals(isNewRequest)) {
    String currentState = redisTemplate.opsForValue().get(redisKey);
    if ("PROCESSING".equals(currentState)) {
        throw new IllegalStateException("Payment is already in progress");
    }
    Booking existingBooking = bookingRepository.findByIdWithTicket(bookingId)
            .orElseThrow(() -> new EntityNotFoundException("Booking not found"));
    return BookingResponseDto.from(existingBooking);
}
```

<details>
<summary>⚡ <b>Показать разбор: как работает SET NX, защита от LazyInitializationException и граничный случай с null</b></summary>

1. **Атомарность на уровне ядра Redis:**
   Метод `setIfAbsent` выполняет команду `SET idempotency:payment:<key> "PROCESSING" NX EX 86400`. Поскольку Redis обрабатывает команды в одном потоке, если два идентичных запроса придут в одну микросекунду, только один получит `true`.
2. **Зачем в ветке `COMPLETED` используется `findByIdWithTicket(bookingId)` (`JOIN FETCH`):**
   В этой ветке мы **не открываем транзакцию** и **не берём пессимистичную блокировку** (`FOR UPDATE`), чтобы не нагружать БД при ретраях. Но маппер `BookingResponseDto.from(existingBooking)` обращается к связанной сущности `booking.getTicket()`. Без `JOIN FETCH` и при отключённом OSIV (`open-in-view: false`) это привело бы к `LazyInitializationException`.
3. **Тонкий граничный случай (Race Condition с блоком `catch`):**
   Если Поток №1 упал в БД и в `catch` удалил ключ (`DEL`), а Поток №2 в эту же микросекунду выполнил `get(redisKey)`, он получит `currentState == null`. Поэтому в production-коде надёжнее явно проверять `if ("COMPLETED".equals(currentState))` для возврата готового ответа, а при `"PROCESSING"` или `null` отклонять запрос как незавершённый.

</details>

---

### Шаг 2. Транзакция оплаты, `FOR UPDATE` и стык с `BookingExpirationJob`

```java
Booking paidBooking = transactionTemplate.execute(status -> {
    Booking booking = bookingRepository.findByIdWithLock(bookingId)
            .orElseThrow(() -> new EntityNotFoundException("Booking not found"));

    if (booking.getStatus() == BookingStatus.PAID) {
        return booking;
    }
    if (booking.getStatus() != BookingStatus.PENDING ||
            booking.getExpiresAt().isBefore(OffsetDateTime.now(clock))) {
        throw new IllegalStateException("Booking is expired or invalid");
    }

    booking.setStatus(BookingStatus.PAID);
    Ticket ticket = booking.getTicket();
    ticket.setStatus(TicketStatus.SOLD);

    return booking;
});
```

<details>
<summary>🤝 <b>Показать разбор: как оплата не конфликтует с фоновой джобой и почему здесь не нужен save()</b></summary>

### 1. Гонка на границе истечения срока оплаты (`PaymentVsExpirationRaceIntegrationTest`)
Что будет, если пользователь нажал «Оплатить» ровно в `12:05:00`, когда `expires_at = 12:05:00`, и в эту же миллисекунду запустилась фоновая джоба `BookingExpirationJob`?
* Метод `findByIdWithLock(bookingId)` выполняет `SELECT ... FOR UPDATE` (блокируя строку в `bookings` и связанный `tickets`).
* Фоновая джоба использует `SELECT ... FOR UPDATE SKIP LOCKED`:
    * Если **оплата успела первой** — она заблокирует строку, проверит `expiresAt`, переведёт статусы в `PAID` и `SOLD`, а фоновая джоба просто **пропустит** заблокированную строку (`SKIP LOCKED`) и не отменит оплаченный билет.
    * Если **джоба успела первой** — оплата подождёт снятия лока, увидит статус `EXPIRED` и штатно отклонит платёж (`Booking is expired or invalid`).

### 2. Почему здесь не нужны `bookingRepository.save()` и `ticketRepository.save()`
Обе сущности (`Booking` и `Ticket`) загружены внутри активной транзакции `TransactionTemplate`, поэтому находятся в состоянии **Managed** (`Persistence Context` Hibernate). При коммите транзакции механизм **Dirty Checking** автоматически обнаружит изменение статусов и отправит два `SQL UPDATE`. Явный вызов `save()` здесь был бы избыточным шумом.

</details>

---

### Шаг 3. Фиксация результата и откат ключа при ошибке

```java
    redisTemplate.opsForValue().set(redisKey, "COMPLETED", Duration.ofHours(24));
    return BookingResponseDto.from(paidBooking);
} catch (Exception ex) {
    redisTemplate.delete(redisKey);
    throw ex;
}
```

<details>
<summary>🔄 <b>Показать разбор: зачем удалять ключ в catch</b></summary>

Если транзакция в PostgreSQL завершилась ошибкой (например, временный сбой соединения с БД или просроченная карта), оставлять ключ в статусе `"PROCESSING"` на 24 часа нельзя — иначе клиент целый день не сможет повторить оплату с тем же ключом идемпотентности. Удаление ключа (`DEL`) в `catch` разблокирует ключ для повторной попытки после устранения причины сбоя.

</details>
