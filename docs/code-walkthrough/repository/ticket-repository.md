# 🎫 Code Walkthrough: `TicketRepository`

> **Исходный код:** [`TicketRepository.java`](../../../src/main/java/com/example/booking/repository/TicketRepository.java)
> **Цель интерфейса:** Обеспечить безопасное чтение списка билетов без `LazyInitializationException` и `N+1` при отключённом OSIV (`JOIN FETCH`) и предоставить эксклюзивную строчную блокировку (`PESSIMISTIC_WRITE` + `lock.timeout`) с пониманием работы **PostgreSQL MVCC** и пула соединений **HikariCP**.

---

## 🔍 1. Пошаговый разбор методов репозитория

### Шаг 1. Чтение списка билетов с `JOIN FETCH` при отключённом OSIV (`findAllWithEventOrderByIdAsc`)

```java
@Query("SELECT t FROM Ticket t JOIN FETCH t.event ORDER BY t.id ASC")
List<Ticket> findAllWithEventOrderByIdAsc();
```

<details>
<summary>⚡ <b>Показать разбор: отключённый OSIV, LazyInitializationException, проблема N+1 и ловушка пагинации HHH90003004</b></summary>

1. **Почему мы отключаем OSIV (`spring.jpa.open-in-view: false`):**
   По умолчанию Spring Boot открывает `Hibernate Session` (и удерживает `Connection` из `HikariCP`) на протяжении всего HTTP-запроса — включая сериализацию JSON и ожидание медленной сети клиента. Под нагрузкой это приводит к **Connection Pool Starvation** (истощению пула соединений).
2. **Почему при `open-in-view: false` возникает `LazyInitializationException`:**
   Связь `Ticket -> Event` настроена как `@ManyToOne(fetch = FetchType.LAZY)`. Обычный `findAll()` загружает только `tickets`, подставляя вместо `Event` ByteBuddy-прокси. После выхода из транзакции сессия закрывается, и попытка контроллера вызвать `ticket.getEvent().getName()` роняет запрос.
3. **Как `JOIN FETCH` побеждает и `LazyInitializationException`, и `N+1`:**
   Вместо `1 + N` отдельных запросов Hibernate генерирует один `INNER JOIN` и сразу инициализирует связанные сущности в памяти:
   ```sql
   SELECT t.*, e.* FROM tickets t INNER JOIN events e ON t.event_id = e.id ORDER BY t.id ASC;
   ```
4. **Подводные камни и альтернативы на собеседовании:**
    * **Ловушка пагинации (`HHH90003004` — In-Memory Pagination):** применять `JOIN FETCH` вместе с `Pageable` (`LIMIT`/`OFFSET`) безопасно только для `@ManyToOne` / `@OneToOne`. Для коллекций (`@OneToMany`) дублирование строк родителя не даёт БД сделать корректный `LIMIT`, и Hibernate выгружает **всю таблицу в RAM JVM** с риском `OutOfMemoryError`.
    * **Альтернатива 1 (`@EntityGraph(attributePaths = {"event"})`):** декларативный граф загрузки поверх стандартных методов Spring Data JPA.
    * **Альтернатива 2 (DTO Projections):** выборка плоского `record` через `SELECT new ...` — ещё экономнее по памяти, так как Hibernate не создаёт снимки состояния сущностей для *Dirty Checking*.

</details>

---

### Шаг 2. Эксклюзивная блокировка строки (`findByIdWithPessimisticLock`) и режимы `LockModeType`

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000")})
@Query("SELECT t FROM Ticket t WHERE t.id = :id")
Optional<Ticket> findByIdWithPessimisticLock(@Param("id") Long id);
```

<details>
<summary>🔒 <b>Показать разбор: фактический SQL (SET LOCAL lock_timeout + FOR UPDATE) и шпаргалка по всем LockModeType</b></summary>

### 1. Что фактически уходит в PostgreSQL (2 команды в транзакции)
1. **Локальный таймаут ожидания блокировки:**
   ```sql
   SET LOCAL lock_timeout = '3000';
   ```
   Ключевое слово `LOCAL` привязывает настройку **строго к текущей транзакции** — при `COMMIT`/`ROLLBACK` и возврате коннекта в пул `HikariCP` она автоматически сбрасывается.
2. **Эксклюзивная блокировка строки (`Row-Level Lock`):**
   ```sql
   SELECT t1_0.id, t1_0.event_id, t1_0.price, t1_0.seat_number, t1_0.status, t1_0.version
   FROM tickets t1_0
   WHERE t1_0.id = ?
   FOR UPDATE;
   ```
    * Конкурирующие потоки на `SELECT ... FOR UPDATE` замирают в очереди на стороне PostgreSQL без расхода CPU в JVM.
    * Если владелец лока держит транзакцию дольше `3000 мс`, PostgreSQL обрывает ожидание с кодом `55P03`, а Spring выбрасывает `CannotAcquireLockException`.

### 2. Шпаргалка по всем режимам `LockModeType` в JPA
* **Оптимистичные (уровень JPA через `@Version`, без блокировок в БД):**
    * `OPTIMISTIC` (`READ`): при коммите делает дополнительный `SELECT version`, проверяя неизменность строки, даже если она не менялась.
    * `OPTIMISTIC_FORCE_INCREMENT` (`WRITE`): принудительно увеличивает `@Version` при коммите, даже если поля сущности не менялись (полезно при изменении дочерних коллекций).
* **Пессимистичные (SQL-блокировки строк в БД):**
    * `PESSIMISTIC_READ` (`SELECT ... FOR SHARE`): разрешает другим транзакциям читать и брать `FOR SHARE`, но запрещает `UPDATE`/`DELETE` и `FOR UPDATE`.
    * `PESSIMISTIC_WRITE` (`SELECT ... FOR UPDATE`): эксклюзивная блокировка (используется у нас).
    * `PESSIMISTIC_FORCE_INCREMENT`: берёт `FOR UPDATE` **и** одновременно инкрементирует `@Version`.

</details>

---

## 🧠 2. Фундаментальные механизмы под капотом (PostgreSQL MVCC и HikariCP)

### Механизм А. Многоверсионное управление конкурентностью (`MVCC`) в PostgreSQL

<details>
<summary>🧬 <b>Показать разбор: как работают xmin/xmax, почему обычные SELECT не блокируются и зачем нужен Autovacuum</b></summary>

1. **Главный принцип MVCC:** *«Читатели не блокируют писателей, а писатели не блокируют читателей».*
   При выполнении `UPDATE` PostgreSQL не перезаписывает строку на диске, а создаёт **новую физическую версию кортежа (`tuple`)** с идентификатором создавшей транзакции (`xmin`), помечая старую версию как устаревшую (`xmax`).
2. **Как это проявляется в трёх стратегиях нашего проекта:**
    * Пока Поток А обновляет билет (`RESERVED`), но ещё не сделал `COMMIT`, обычный запрос `GET /tickets` мгновенно читает **старый закоммиченный снимок (`AVAILABLE`)** без ожидания.
    * `OptimisticBookingStrategy` (обычный `SELECT`) тоже читает старый снимок (`version = 0`), но при попытке выполнить `UPDATE` ждёт коммита Потока А и получает `ObjectOptimisticLockingFailureException`.
    * `PessimisticBookingStrategy` (`SELECT ... FOR UPDATE`) игнорирует чтение старого снимка и ставит Поток Б в очередь ожидания до коммита Потока А.
3. **Подводные камни MVCC:**
    * **Dead Tuples & Table Bloat:** частые обновления одних и тех же строк оставляют «мёртвые» версии кортежей, которые очищает фоновый процесс **Autovacuum**.
    * **Lost Update на уровне `Read Committed`:** сам по себе MVCC не спасает от перезаписи при цикле `SELECT -> изменение в Java -> UPDATE`, поэтому необходимы `@Version` или `FOR UPDATE`.

</details>

---

### Механизм Б. Пул соединений `HikariCP` и защита от `Connection Pool Starvation`

<details>
<summary>🏊 <b>Показать разбор: устройство ConcurrentBag и 3 правила защиты пула соединений</b></summary>

1. **Зачем нужен пул соединений:**
   Открытие нового TCP/SSL-соединения и форк процесса в PostgreSQL занимает `20–50 мс`. `HikariCP` заранее держит пул открытых коннектов (`maximum-pool-size = 10` по умолчанию) и выдаёт их в аренду на время `@Transactional`.
2. **Почему `HikariCP` быстрее аналогов:**
   Использует lock-free структуру `ConcurrentBag` (на базе `ThreadLocal` и `CopyOnWriteArrayList`) и минимальные байткод-прокси вокруг JDBC-объектов.
3. **3 правила защиты пула соединений в `ticket-booking-service`:**
    * Отключённый OSIV (`open-in-view: false`) — не держим коннект во время сетевого ответа клиенту.
    * Обязательный `lock_timeout = 3000` в `PessimisticBookingStrategy` — не даём очередям на `FOR UPDATE` забить все 10 коннектов пула и повесить весь сервис (`SQLTransientConnectionException`).
    * Захват распределённого лока Redisson **снаружи** `TransactionTemplate` в `DistributedLockBookingStrategy` — не занимаем коннект из `HikariCP`, пока поток ждёт своей очереди в Redis.

</details>

