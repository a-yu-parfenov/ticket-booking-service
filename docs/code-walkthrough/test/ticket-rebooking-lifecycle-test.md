# 🔄 Code Walkthrough: `TicketRebookingLifecycleIntegrationTest`

> **Исходный код:** [`TicketRebookingLifecycleIntegrationTest.java`](../../../src/test/java/com/example/booking/TicketRebookingLifecycleIntegrationTest.java)
> **Цель класса:** Проверить сквозной жизненный цикл билета при смене покупателя (*Re-booking after Expiration*) для всех трёх стратегий бронирования, корректность схемы БД PostgreSQL (**Partial Unique Index**) и непрерывность инкремента оптимистичной версии `@Version` (`0 → 1 → 2 → 3 → 4`).

---

## 🏗️ 1. Архитектурный обзор: траектория состояний билета и версий `@Version`

```text
[Старт: version=0, AVAILABLE]
       │
       ├──► Шаг 1 (User A: strategy.book)        ──► Ticket: RESERVED (version=1) | Booking #1: PENDING
       │
       ├──► Шаг 2 (clock +6 мин -> ExpirationJob) ──► Ticket: AVAILABLE (version=2) | Booking #1: EXPIRED
       │
       ├──► Шаг 3 (User B: strategy.book)        ──► Ticket: RESERVED (version=3) | Booking #2: PENDING
       │
       └──► Шаг 4 (User B: payBooking)           ──► Ticket: SOLD (version=4)      | Booking #2: PAID
```

---

## 🔍 2. Пошаговый разбор теста

### Шаг 1. Бронирование, истечение TTL через `MutableClock` и возврат билета в продажу

```java
Booking firstBooking = strategy.book(ticketId, "user-A");
// ...
clock.add(java.time.Duration.ofMinutes(6));
bookingExpirationJob.cleanupExpiredBookings();

Booking expiredBooking = bookingRepository.findById(firstBooking.getId()).orElseThrow();
Ticket releasedTicket = ticketRepository.findById(ticketId).orElseThrow();
assertThat(expiredBooking.getStatus()).isEqualTo(BookingStatus.EXPIRED);
assertThat(releasedTicket.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
assertThat(releasedTicket.getVersion()).isEqualTo(2L);
```

<details>
<summary>🕰️ <b>Показать разбор: почему перемотка MutableClock лучше ручной правки expiresAt в БД и контроль version=2</b></summary>

1. **Честная эмуляция течения времени (`clock.add(Duration.ofMinutes(6))`):**
   Вместо искусственного изменения `firstBooking.setExpiresAt(...)` через `save()` в БД мы переводим виртуальные часы вперёд на 6 минут (превышая 5-минутный TTL брони) и вызываем `cleanupExpiredBookings()`.
2. **Контроль ручного инкремента `@Version` в нативном CTE:**
   После бронирования `user-A` версия билета стала `1L`. Фоновая джоба освобождает билет нативным SQL-запросом в обход Hibernate — ассерт `version == 2L` доказывает, что CTE корректно увеличил версию и подготовил билет к безопасному повторному бронированию.

</details>

---

### Шаг 2. Повторное бронирование новым покупателем и защита на уровне схемы PostgreSQL

```java
Booking secondBooking = strategy.book(ticketId, "user-B");
assertThat(secondBooking.getId()).isNotEqualTo(firstBooking.getId());
// ...
BookingResponseDto paidDto = paymentService.payBooking(secondBooking.getId(), UUID.randomUUID().toString());
// ...
assertThat(bookingRepository.count()).isEqualTo(2L);
```

<details>
<summary>🗄️ <b>Показать разбор: почему обычный UNIQUE(ticket_id) сломал бы систему и как спасает Partial Unique Index</b></summary>

1. **Ловушка обычного `UNIQUE`-ограничения:**
   Частая ошибка при проектировании таблиц бронирования — повесить безусловный уникальный индекс на `bookings.ticket_id`:
   ```sql
   -- ❌ Ошибка: запретит повторно бронировать билет даже после отмены (EXPIRED)!
   ALTER TABLE bookings ADD CONSTRAINT uq_ticket UNIQUE (ticket_id);
   ```
   При первом бронировании такой индекс сработает, но после истечения срока жизни (`EXPIRED`) попытка второго покупателя (`user-B`) забронировать этот же билет упадёт с `DataIntegrityViolationException`.
2. **Правильное решение в PostgreSQL — частичный уникальный индекс (*Partial Unique Index*):**
   ```sql
   CREATE UNIQUE INDEX uk_bookings_active_ticket
       ON bookings (ticket_id)
       WHERE status IN ('PENDING', 'PAID');
   ```
   Индекс контролирует уникальность **только для активных броней**, позволяя хранить в таблице полную историю отменённых (`EXPIRED`) записей для одного `ticket_id`. Ассерт `bookingRepository.count() == 2L` подтверждает, что обе записи (`EXPIRED` + `PAID`) корректно сосуществуют в базе данных.

</details>
