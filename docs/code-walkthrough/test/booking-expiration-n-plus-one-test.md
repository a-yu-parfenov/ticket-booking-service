# 🚀 Code Walkthrough: `BookingExpirationJobNPlusOneTest`

> **Исходный код:** [`BookingExpirationJobNPlusOneTest.java`](../../../src/test/java/com/example/booking/BookingExpirationJobNPlusOneTest.java)
> **Цель класса:** Регрессионный тест производительности (*Performance Regression Test*). Гарантирует, что фоновая очистка `BookingExpirationJob` не деградирует обратно в проблему `N+1` и выполняет работу строго за **1 SQL-запрос** и **0 загрузок сущностей в JVM**.

---

## 📊 1. Сравнение «Было (ORM-цикл) vs Стало (PostgreSQL CTE)» на 5 бронях

| Метрика | ❌ Было (наивный ORM-цикл) | ✅ Стало (PostgreSQL CTE) | Выигрыш |
| :--- | :--- | :--- | :--- |
| **Количество SQL-запросов** | **16 запросов** (`1` SELECT bookings + `5` SELECT tickets + `5` UPDATE tickets + `5` UPDATE bookings) | **1 запрос** (модифицирующий `WITH ... UPDATE ... RETURNING`) | **в 16 раз меньше** сетевых round-trip |
| **Загружено сущностей в JVM** | **10 сущностей** (`5` Booking + `5` Ticket + снимки состояния для Dirty Checking) | **0 сущностей** (`entityLoads == 0`) | **0 накладных расходов** на память и GC |

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Подсчёт реальных SQL-запросов через `Hibernate Statistics`

```java
SessionFactory sessionFactory = entityManagerFactory.unwrap(SessionFactory.class);
Statistics statistics = sessionFactory.getStatistics();
statistics.setStatisticsEnabled(true);
statistics.clear();

bookingExpirationJob.cleanupExpiredBookings();

long totalQueries = statistics.getPrepareStatementCount();
long entityLoads = statistics.getEntityLoadCount();

assertThat(totalQueries).isEqualTo(1L);
assertThat(entityLoads).isZero();
```

<details>
<summary>📈 <b>Показать разбор: как работает Hibernate Statistics, оптимизация выхода из цикла и datasource-proxy</b></summary>

1. **Зачем нужен регрессионный контроль количества SQL-запросов:**
   Даже если сегодня метод работает за 1 запрос, завтра другой разработчик может добавить ленивый геттер или переписать логику на JPA-сущности и незаметно вернуть `N+1`. Такой тест мгновенно поймает деградацию в CI.
2. **Почему на 5 записях выполняется ровно 1 запрос (а не 2):**
   В `BookingExpirationJob` работает условие `while (batchReleased == BATCH_SIZE)`. Поскольку первый батч обновил `5` строк (`5 < 100`), джоба сразу понимает, что хвоста в БД нет, и не делает второй холостой запрос.
3. **Важное ограничение `SessionFactory.getStatistics()` (вопрос на собеседовании):**
    * `Hibernate Statistics` считает только те запросы, которые прошли через `EntityManager` / Hibernate (`@Query` в Spring Data JPA сюда попадает).
    * Если в коде появятся запросы через чистый `JdbcTemplate` в обход Hibernate, `SessionFactory.getStatistics()` их не увидит. Для полного перехвата на уровне JDBC-драйвера в продакшен-тестах используют библиотеку **`datasource-proxy`** (`net.ttddyy:datasource-proxy`).
    * В продакшене `hibernate.generate_statistics` держат выключенным (`false`), так как атомарные счётчики статистики вносят небольшой оверхед под высокой многопоточной нагрузкой.

</details>

---

### Шаг 2. Проверка ручного инкремента `@Version` (`t.getVersion() == 1L`)

```java
List<Ticket> tickets = ticketRepository.findAll();
assertThat(tickets).hasSize(expiredCount)
        .allMatch(t -> t.getStatus() == TicketStatus.AVAILABLE && t.getVersion() == 1L);
```

<details>
<summary>🔢 <b>Показать разбор: как этот assert защищает OptimisticBookingStrategy</b></summary>

Нативный SQL-запрос (`releaseExpiredBookingsBatch`) обходит Hibernate и не обновляет колонку оптимистичной блокировки автоматически. Проверка `t.getVersion() == 1L` гарантирует, что в CTE не забыли `version = version + 1`, а значит любая параллельная транзакция в `OptimisticBookingStrategy`, читавшая билет до отмены, корректно получит `ObjectOptimisticLockingFailureException`.

</details>

