# 🧪 Code Walkthrough: `AbstractIntegrationTest`

> **Исходный код:** [`AbstractIntegrationTest.java`](../../../src/test/java/com/example/booking/AbstractIntegrationTest.java)
> **Цель класса:** Создать единую высокоскоростную базу для всех интеграционных тестов с настоящими PostgreSQL 16 и Redis 7 (паттерн **Singleton Testcontainers** + `@ServiceConnection`), кэшированием `ApplicationContext`, детерминированным временем (`MutableClock`) и безопасной очисткой инфраструктуры без утечек соединений.

---

## 🏗️ 1. Архитектурный обзор: жизненный цикл тестовой инфраструктуры

```text
[Запуск mvn verify / JUnit 5]
        │
        ▼ (1 раз при загрузке класса AbstractIntegrationTest)
[static { POSTGRES.start(); REDIS.start(); }] ──► Поднимает 2 контейнера на случайных портах + сторож Ryuk
        │
        ▼ (1 раз для всех наследников с одинаковым контекстом)
[@SpringBootTest + @ServiceConnection] ─────────► Подменяет URL/порты БД и Redis + накатывает Liquibase
        │
        ├──► Тест 1: @BeforeEach (сброс Clock + deleteAllInBatch + RedisCallback flushAll) ──► @Test 1
        ├──► Тест 2: @BeforeEach (сброс Clock + deleteAllInBatch + RedisCallback flushAll) ──► @Test 2
        └──► Завершение JVM ───────────────────► Контейнер Ryuk автоматически удаляет PostgreSQL и Redis
```

---

## 🔍 2. Пошаговый разбор кода

### Шаг 1. Кэширование `ApplicationContext` в Spring Test и правила для наследников

```java
@SpringBootTest
@Import(TestClockConfig.class)
public abstract class AbstractIntegrationTest {
```

<details>
<summary>⚡ <b>Показать разбор: как Spring кэширует контекст и почему нельзя бездумно добавлять @MockitoBean / @TestPropertySource</b></summary>

1. **Почему без кэширования тесты шли бы вечно:**
   Поднятие полного контекста Spring Boot (сканирование бинов, пул `HikariCP`, миграции Liquibase, валидация схемы Hibernate) занимает 3–5 секунд. Если бы контекст поднимался заново для каждого тестового класса, прогон 20 классов занял бы больше минуты.
2. **Как работает кэш контекстов (`ContextCache`):**
   Spring Test запоминает конфигурацию контекста и **переиспользует один и тот же кэшированный `ApplicationContext`** для всех наследников `AbstractIntegrationTest` с идентичными настройками.
3. **Важное правило для классов-наследников:**
   * Не добавляйте в классы-наследники `@MockitoBean` / `@MockitoSpyBean` или `@TestPropertySource`, если в этом нет острой необходимости.
   * Любая такая аннотация меняет ключ кэша контекста и заставляет Spring поднять отдельный второй `ApplicationContext` и заново прогнать миграции Liquibase для этого класса (хотя сами `static`-контейнеры PostgreSQL и Redis останутся общими).

</details>

---

### Шаг 2. Паттерн Singleton Testcontainers и магия `@ServiceConnection`

```java
@ServiceConnection
static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

@ServiceConnection(name = "redis")
static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
        .withExposedPorts(6379);

static {
    POSTGRES.start();
    REDIS.start();
}
```

<details>
<summary>🐳 <b>Показать разбор: почему здесь нет @Testcontainers/@Container, зачем name = "redis" и кто удаляет контейнеры</b></summary>

1. **Почему здесь `static { ... }`, а не аннотации `@Testcontainers` и `@Container`:**
   * Аннотации `@Testcontainers` + `@Container` привязывают жизненный цикл контейнера к **одному тестовому классу**: после завершения первого класса JUnit остановит PostgreSQL и Redis, а перед вторым классом поднимет их заново (теряя по 3–4 секунды на каждый класс, плюс смена случайных портов ломает кэш Spring Context).
   * Ручной запуск в блоке `static { ... }` (паттерн **Singleton Containers**) поднимает контейнеры **ровно один раз** на всю JVM.
2. **Кто удаляет контейнеры после завершения тестов (Testcontainers Ryuk):**
   * Вызова `POSTGRES.stop()` в коде нет намеренно. При старте Testcontainers поднимает рядом лёгкий служебный контейнер-сторож **Ryuk**, который отслеживает завершение процесса JVM и сам удаляет все созданные контейнеры и сети.
3. **Как работает `@ServiceConnection` (Spring Boot 3.1+):**
   * Заменяет устаревший `@DynamicPropertySource`: автоматически считывает динамические порты, хосты и креды из запущенных контейнеров и подставляет их в Spring Environment поверх `application.yml`.
   * Для нетипизированного `GenericContainer` (поскольку у официального Testcontainers нет отдельного `RedisContainer`) мы явно подсказываем Spring через `name = "redis"`, что этот контейнер нужно связать со свойствами `spring.data.redis.*` (и с `Redisson`).

</details>

---

### Шаг 3. Сброс `MutableClock`, `deleteAllInBatch()` и защита пула соединений Redis (`RedisCallback`)

```java
@Autowired
protected MutableClock clock;

@BeforeEach
void resetClock() {
    clock.setInstant(TestClockConfig.DEFAULT_TEST_INSTANT);
}

@BeforeEach
void cleanUpInfrastructure() {
    bookingRepository.deleteAllInBatch();
    ticketRepository.deleteAllInBatch();
    eventRepository.deleteAllInBatch();

    redisTemplate.execute((RedisCallback<Void>) connection -> {
        connection.serverCommands().flushAll();
        return null;
    });
}
```

<details>
<summary>🧹 <b>Показать разбор: почему не @Transactional на тесте, deleteAllInBatch() vs deleteAll() и утечка коннектов Redis</b></summary>

1. **Почему `MutableClock` не `final` и сбрасывается в `@BeforeEach`:**
   * В отличие от продакшн-кода (где используется конструкторное внедрение `private final Clock clock`), в базовом тестовом классе удобно использовать field injection (`@Autowired protected MutableClock clock`), чтобы не заставлять каждый класс-наследник писать длинный `super(...)` конструктор.
   * Поскольку бин `MutableClock` общий на весь кэшированный контекст, `resetClock()` перед каждым тестом возвращает виртуальные часы в исходную точку (`DEFAULT_TEST_INSTANT`).
2. **Почему для очистки используется `@BeforeEach`, а НЕ `@Transactional` на тестовом методе:**
   * Если повесить `@Transactional` на `@Test`, Spring откроет транзакцию только в **основном потоке теста**. Дочерние потоки из `ExecutorService` (наши 20 конкурирующих покупателей) работают в **своих отдельных транзакциях** и из-за уровня изоляции `READ COMMITTED` в PostgreSQL просто **не увидят незакоммиченные данные** основного потока теста.
3. **Почему `deleteAllInBatch()`, а не `deleteAll()` и строгий порядок таблиц:**
   * Обычный `deleteAll()` в Spring Data JPA сначала делает `SELECT * FROM table`, загружает все сущности в память JVM, а потом генерирует по одному `DELETE FROM table WHERE id = ?` на каждую запись (`N+1`). `deleteAllInBatch()` выполняет один быстрый `DELETE FROM table` на уровне SQL.
   * Удаление идёт строго от дочерних таблиц к родительским (`bookings` → `tickets` → `events`), чтобы не нарушить ограничения внешних ключей (*Foreign Keys*).
4. **Ловушка утечки соединений Redis (`getConnection()` vs `RedisCallback`):**
   * *Антипаттерн:* вызов `redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll()` открывает нативное соединение Lettuce/Jedis из пула и **не закрывает его** (не возвращает в пул). На 4 тестах это незаметно, но на 50 тестах пул соединений Redis исчерпается и тесты зависнут!
   * *Правильное решение:* `redisTemplate.execute((RedisCallback<Void>) ...)` гарантирует корректное открытие и автоматический возврат соединения обратно в пул после выполнения `FLUSHALL`.

</details>
