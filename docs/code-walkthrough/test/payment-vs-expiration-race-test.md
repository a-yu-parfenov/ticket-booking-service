# ⚔️ Code Walkthrough: `PaymentVsExpirationRaceIntegrationTest`

> **Исходный код:** [`PaymentVsExpirationRaceIntegrationTest.java`](../../../src/test/java/com/example/booking/PaymentVsExpirationRaceIntegrationTest.java)
> **Цель класса:** Проверить самый опасный стык распределённой системы — одновременную атаку `PaymentService` (`SELECT ... FOR UPDATE`) и `BookingExpirationJob` (`FOR UPDATE SKIP LOCKED`) на одну и ту же бронь в момент истечения срока жизни (`expiresAt`), гарантировав 100% отсутствие «билетов-призраков».

---

## 🏗️ 1. Архитектурный обзор: два единственно допустимых исхода гонки

```text
                       ┌──► Вариант А (Победила оплата):   Booking = PAID    + Ticket = SOLD      + Redis = "COMPLETED"
[Гонка на границе TTL] ┤
                       └──► Вариант Б (Победила джоба):    Booking = EXPIRED + Ticket = AVAILABLE + Redis = удалён (DEL)

❌ Любая другая комбинация (PAID + AVAILABLE или EXPIRED + SOLD) считается критической рассинхронизацией!
```

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Управляемая гонка на 20 раундов с помощью `MutableClock`

```java
if (currentRound % 2 == 0) {
    // В чётных раундах переводим часы ДО запуска джобы — победит ExpirationJob!
    clock.add(java.time.Duration.ofSeconds(2));
} else {
    // В нечётных раундах даём микрофору оплате (10 мс), чтобы она вошла в транзакцию ДО истечения TTL,
    // а затем переводим часы, чтобы джоба ударила прямо в заблокированную строку (FOR UPDATE SKIP LOCKED)!
    Thread.sleep(10);
    clock.add(java.time.Duration.ofSeconds(2));
}
```

<details>
<summary>🕰️ <b>Показать разбор: как MutableClock позволяет воспроизвести оба исхода гонки без Flaky-эффекта</b></summary>

1. **Проблема обычных тестов на границе времени:**
   Если просто поставить `expiresAt = now + 15 мс` без управления часами, на одном сервере всегда будет побеждать быстрый поток оплаты (`20:0`), а ветка с блокировкой джобы вообще никогда не протестируется.
2. **Как `MutableClock` решает эту задачу:**
    * Бронь создаётся с запасом `expiresAt = now + 1 секунда`.
    * **В чётных раундах** Поток №2 мгновенно переводит виртуальные часы вперёд на `+2 секунды` и запускает `cleanupExpiredBookings()`. Джоба первой захватывает строку, переводит её в `EXPIRED`, а `PaymentService` ждёт на `FOR UPDATE`, видит `EXPIRED` и отклоняет платёж.
    * **В нечётных раундах** мы даём оплате микрофору (`10 мс`), чтобы она успела захватить `FOR UPDATE` при валидном `expiresAt`, а затем переводим часы на `+2 секунды` — джоба запускается ровно в тот момент, когда строка заблокирована оплатой, и корректно перешагивает её через `FOR UPDATE SKIP LOCKED`.
3. **Зачем сбрасывать `clock.setInstant(...)` в начале каждого раунда:**
   За 20 раундов виртуальные часы сдвигаются на `+40 секунд`. Сброс в начале итерации гарантирует идентичные начальные условия для каждого раунда.

</details>

---

### Шаг 2. Проверка жёсткого инварианта агрегата (`Booking` + `Ticket` + `Redis`)

```java
if (paymentSucceeded) {
    paymentWonCount.incrementAndGet();
    assertThat(finalBooking.getStatus()).isEqualTo(BookingStatus.PAID);
    assertThat(finalTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
    assertThat(redisTemplate.opsForValue().get("idempotency:payment:" + idempotencyKey))
            .isEqualTo("COMPLETED");
} else {
    expirationWonCount.incrementAndGet();
    assertThat(finalBooking.getStatus()).isEqualTo(BookingStatus.EXPIRED);
    assertThat(finalTicket.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
    assertThat(redisTemplate.hasKey("idempotency:payment:" + idempotencyKey)).isFalse();
}
```

<details>
<summary>🛡️ <b>Показать разбор: защита от «билетов-призраков» и проверка победы обеих сторон</b></summary>

1. **Отсутствие «билетов-призраков»:**
   Без согласованной блокировки обеих таблиц (`findByIdWithLock` с `JOIN FETCH b.ticket FOR UPDATE` в оплате и модифицирующий CTE с `FOR UPDATE SKIP LOCKED` в джобе) могла бы возникнуть ситуация, когда бронь отменена (`EXPIRED`), но билет продан (`SOLD`), или наоборот — деньги списаны (`PAID`), а билет снова выставлен в продажу (`AVAILABLE`).
2. **Контроль покрытия обеих веток в конце теста:**
   Ассерты `paymentWonCount.get() > 0` и `expirationWonCount.get() > 0` гарантируют, что за 20 раундов реального столкновения потоков оба механизма (и `SKIP LOCKED` в джобе, и откат оплаты при обнаружении `EXPIRED` под `FOR UPDATE`) отработали хотя бы по несколько раз.

</details>


