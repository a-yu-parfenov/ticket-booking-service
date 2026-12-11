# 📊 Code Walkthrough: `BookingExpirationBatchIntegrationTest`

> **Исходный код:** [`BookingExpirationBatchIntegrationTest.java`](../../../src/test/java/com/example/booking/BookingExpirationBatchIntegrationTest.java)
> **Цель класса:** Проверить работу многобатчевого цикла очистки в `BookingExpirationJob` при накопленном бэклоге (`250` просроченных + `5` активных броней при `BATCH_SIZE = 100`), доказав через `Hibernate Statistics`, что джоба делает ровно **3 SQL-запроса (`100 + 100 + 50`)**, загружает **0 сущностей в JVM** и корректно инкрементирует `@Version` у билетов.

---

## 🔍 1. Пошаговый разбор теста

### Шаг 1. Оптимизация подготовки тестовых данных (`saveAll` и нюанс `IDENTITY`)

```java
tickets = ticketRepository.saveAll(tickets);
// ...
bookingRepository.saveAll(bookings);
```

<details>
<summary>💾 <b>Показать разбор: почему saveAll() в разы быстрее save() в цикле и как влияет GenerationType.IDENTITY</b></summary>

1. **Экономия на транзакциях:**
   Вызов `repository.save()` 255 раз в цикле открывает, коммитит и закрывает **255 отдельных транзакций**, что тратит много времени на сетевые round-trip до PostgreSQL. Сбор объектов в `List` и вызов `saveAll()` объединяет все операции в **одну транзакцию**.
2. **Важный нюанс про `GenerationType.IDENTITY` vs `SEQUENCE`:**
   У сущностей `Ticket` и `Booking` первичный ключ генерируется через `GenerationType.IDENTITY` (`BIGSERIAL`). В Hibernate эта стратегия **отключает JDBC batching для `INSERT`**, так как Hibernate вынужден получать сгенерированный `id` сразу после каждой вставки. (Настоящая пакетная склейка `INSERT` в один сетевой пакет работает только со стратегией `GenerationType.SEQUENCE` и `allocationSize`).

</details>

---

### Шаг 2. Программный аудит SQL-запросов через `Hibernate Statistics`

```java
SessionFactory sessionFactory = entityManagerFactory.unwrap(SessionFactory.class);
Statistics statistics = sessionFactory.getStatistics();
statistics.setStatisticsEnabled(true);
statistics.clear();

bookingExpirationJob.cleanupExpiredBookings();

long totalQueries = statistics.getPrepareStatementCount();
long entityLoads = statistics.getEntityLoadCount();

assertThat(totalQueries).isEqualTo(3L);
assertThat(entityLoads).isZero();
```

<details>
<summary>📈 <b>Показать разбор: математика 3 батчей (100 + 100 + 50) и контроль отсутствия N+1</b></summary>

1. **Математика цикла `do { ... } while (batchReleased == BATCH_SIZE)`:**
    * **Батч № 1:** обновляет `100` строк → возвращает `100` (`== BATCH_SIZE`, цикл продолжается).
    * **Батч № 2:** обновляет `100` строк → возвращает `100` (`== BATCH_SIZE`, цикл продолжается).
    * **Батч № 3:** обновляет оставшиеся `50` строк → возвращает `50` (`< BATCH_SIZE`, очередь пуста — цикл завершается).
    * Итого: `statistics.getPrepareStatementCount()` равен строго **`3`**.
2. **Доказательство отсутствия ORM-накладных расходов:**
    * `statistics.getEntityLoadCount()` равен **`0`** — модифицирующий PostgreSQL CTE обновляет таблицы `bookings` и `tickets` напрямую в БД, не загружая ни одной сущности в память JVM.
3. **Совет по изоляции в общем контексте:**
    * Поскольку `SessionFactory` переиспользуется между всеми наследниками `AbstractIntegrationTest`, в продакшн-тестах статистику удобно выключать обратно в блоке `finally { statistics.setStatisticsEnabled(false); }`.

</details>

---

### Шаг 3. Проверка конечных статусов и оптимистичной версии (`@Version`)

```java
assertThat(allTickets.stream().filter(t -> t.getStatus() == TicketStatus.AVAILABLE && t.getVersion() == 1L).count())
        .isEqualTo(expiredCount);
assertThat(allTickets.stream().filter(t -> t.getStatus() == TicketStatus.RESERVED && t.getVersion() == 0L).count())
        .isEqualTo(activeCount);
```

<details>
<summary>🔢 <b>Показать разбор: зачем проверять version == 1L у освобождённых билетов</b></summary>

Нативный SQL-запрос (`releaseExpiredBookingsBatch`) обходит Hibernate и не обновляет колонку `@Version` сам. Эта проверка гарантирует, что ручной инкремент `version = version + 1` в CTE сработал для всех `250` освобождённых билетов (защищая `OptimisticBookingStrategy` от гонок), а `5` активных билетов остались нетронутыми (`version == 0L`).

</details>
