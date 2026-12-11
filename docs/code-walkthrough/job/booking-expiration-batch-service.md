# ⚙️ Code Walkthrough: `BookingExpirationBatchService`

> **Исходный код:** [`BookingExpirationBatchService.java`](../../../src/main/java/com/example/booking/job/service/BookingExpirationBatchService.java)
> **Цель класса:** Изолировать обработку одного батча просроченных броней в **отдельной короткой транзакции** (`@Transactional(timeout = 5)`), обойдя ограничение Spring AOP *Self-Invocation*, и обеспечить детерминированную работу со временем через бин `Clock`.

---

## 🏗️ 1. Архитектурный обзор: матрёшка вызова между `BookingExpirationJob` и `BookingExpirationBatchService`

```text
BookingExpirationJob (цикл do-while)
   ├── Итерация 1 ──► [Spring CGLIB Proxy] ──► BEGIN TX ──► SQL CTE (100 строк) ──► COMMIT (лок снят!)
   ├── Итерация 2 ──► [Spring CGLIB Proxy] ──► BEGIN TX ──► SQL CTE (100 строк) ──► COMMIT (лок снят!)
   └── Итерация 3 ──► [Spring CGLIB Proxy] ──► BEGIN TX ──► SQL CTE (50 строк)  ──► COMMIT ──► Конец цикла
```

<details>
<summary>🧠 <b>Показать разбор: ловушка Self-Invocation в Spring AOP и 3 альтернативных подхода</b></summary>

### 1. Какую проблему решаем (Self-Invocation Trap)
Аннотация `@Transactional` работает не внутри байткода метода, а через **динамический прокси-объект (CGLIB / JDK Dynamic Proxy)**, которым Spring оборачивает бин снаружи:
* Когда внешний код вызывает `job.cleanupExpiredBookings()`, вызов проходит через Proxy.
* Но если внутри `BookingExpirationJob` написать цикл и вызывать соседний метод этого же класса `this.releaseNextBatch(100)`, вызов идёт по прямой ссылке `this` внутри целевого объекта, **полностью минуя внешний Spring Proxy**.
* **К чему это приведёт:**
    1. Если на внешнем методе нет `@Transactional` — внутренний метод выполнится вообще без транзакции (`TransactionRequiredException` на `@Modifying`-запросе).
    2. Если на внешнем методе есть `@Transactional` — все 20 итераций цикла склеятся в **одну длинную транзакцию**, удерживая строчные блокировки и соединение `HikariCP` до конца всего цикла.

### 2. Почему вынос в отдельный бин — самое чистое решение
Когда `BookingExpirationJob` вызывает `expirationBatchService.releaseNextBatch(100)`, вызов проходит через внешний прокси-бин. На **каждой итерации цикла** Spring открывает новую короткую транзакцию, обновляет 100 строк, мгновенно делает `COMMIT`, снимает блокировки и возвращает коннект в пул.

### 3. Альтернативы и их компромиссы
* **Альтернатива А (`TransactionTemplate` внутри `BookingExpirationJob`):** рабочий вариант без создания второго класса, но смешивает оркестрацию цикла с управлением транзакциями.
* **Альтернатива Б (`@Lazy @Autowired` self-injection или `AopContext.currentProxy()`):** считается антипаттерном — создаёт циклическую зависимость или привязывает бизнес-код к внутренностям Spring AOP (`@EnableAspectJAutoProxy(exposeProxy = true)`).
* **Альтернатива В (AspectJ Compile-Time / Load-Time Weaving):** встраивает аспекты прямо в байткод и решает проблему `this`-вызовов, но усложняет сборку проекта (требует `ajc`-компилятор или `-javaagent` при запуске JVM).

</details>

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Короткая транзакция и детерминированное время (`Clock`)

```java
@Transactional(timeout = 5)
public int releaseNextBatch(int batchSize) {
    return bookingRepository.releaseExpiredBookingsBatch(OffsetDateTime.now(clock), batchSize);
}
```

<details>
<summary>🕰️ <b>Показать разбор: почему OffsetDateTime.now() без аргументов — антипаттерн и как работает Clock</b></summary>

### 1. Проблемы вызова `OffsetDateTime.now()` без аргументов
Внутри себя метод без аргументов вызывает `OffsetDateTime.now(Clock.systemDefaultZone())`, что создаёт две проблемы:
1. **Привязка к таймзоне ОС (`ZoneId.systemDefault()`):** на ноутбуке разработчика может быть `Europe/Moscow (+03:00)`, а в Docker-контейнере продакшена или CI — `UTC (+00:00)`. Это источник плавающих багов на границах суток.
2. **Невозможность управлять временем в тестах:** чтобы проверить истечение 5-минутной брони без `Clock`, приходится либо ставить `Thread.sleep(300_000)`, либо подменять статические методы через тяжеловесный `Mockito.mockStatic(...)`.

### 2. Преимущества внедрения бина `Clock`
* **Единый стандарт UTC в продакшене:** в `AppConfig` зарегистрирован `Clock.systemUTC()`, поэтому все временные метки гарантированно создаются в UTC (`+00:00`), независимо от локали сервера.
* **«Машина времени» в тестах:** в интеграционных тестах (`TestClockConfig`) мы подменяем бин на `MutableClock` и мгновенно перематываем время вперёд за 0 наносекунд (`clock.add(Duration.ofMinutes(5))`).

### 3. Правило консистентности
Все точки системы (создание брони в `BookingStrategy`, проверка оплаты в `PaymentService`, очистка в `BookingExpirationBatchService`) обязаны брать время из одного и того же бина `Clock`.

</details>
