# 🕰️ Code Walkthrough: `TestClockConfig`

> **Исходный код:** [`TestClockConfig.java`](../../../src/test/java/com/example/booking/config/TestClockConfig.java)
> **Цель класса:** Подменить системные часы `Clock.systemUTC()` на управляемую «машину времени» (`MutableClock` из `threeten-extra`) для детерминированного тестирования TTL броней без `Thread.sleep()` и вывести компактную диагностику поднятого тестового контекста через `ApplicationReadyEvent`.

---

## 🔍 1. Пошаговый разбор кода

### Шаг 1. Подмена бина времени через `@TestConfiguration` и `@Primary`

```java
@TestConfiguration
public class TestClockConfig {

    public static final Instant DEFAULT_TEST_INSTANT = Instant.parse("2026-01-01T12:00:00Z");

    @Bean
    @Primary
    public MutableClock mutableClock() {
        return MutableClock.of(DEFAULT_TEST_INSTANT, ZoneOffset.UTC);
    }
```

<details>
<summary>⏱️ <b>Показать разбор: почему нужен изменяемый MutableClock, зачем @Primary и почему @TestConfiguration требует @Import</b></summary>

1. **Почему нельзя обойтись стандартным `Clock.fixed(...)`:**
    * Стандартные реализации `java.time.Clock` (`systemUTC`, `fixed`, `offset`) **неизменяемы (immutable)**.
    * Spring внедряет ссылку на бин `Clock` в сервисы и джобы один раз при старте `ApplicationContext`. Подменить ссылку на новый объект внутри работающего теста невозможно — нужно менять состояние *внутри* уже внедрённого экземпляра, что и делает `MutableClock` (наследник `java.time.Clock`).
2. **Зачем нужна аннотация `@Primary`:**
    * В основном коде (`AppConfig`) уже зарегистрирован бин `clock()` типа `Clock`.
    * В Spring Boot 2.1+ переопределение бинов с одинаковым именем по умолчанию отключено (`spring.main.allow-bean-definition-overriding=false`), а при наличии двух бинов типа `Clock` без `@Primary` Spring упал бы с `NoUniqueBeanDefinitionException`. Аннотация `@Primary` делает `MutableClock` главным кандидатом при внедрении.
3. **Почему `@TestConfiguration` подключается через `@Import` в `AbstractIntegrationTest`:**
    * Классы с `@TestConfiguration` намеренно игнорируются обычным `@ComponentScan` Spring Boot, чтобы тестовые бины не засоряли срезы вроде `@WebMvcTest`. Поэтому мы подключаем его явно через `@Import(TestClockConfig.class)`.
4. **Изоляция состояния (Stateful Bean):**
    * Поскольку `MutableClock` — синглтон в общем кэшированном контексте, в `AbstractIntegrationTest` метод `@BeforeEach resetClock()` перед каждым тестом возвращает часы в `DEFAULT_TEST_INSTANT`.

</details>

---

### Шаг 2. Диагностика контекста после старта через `ApplicationReadyEvent`

```java
@EventListener(ApplicationReadyEvent.class)
public void logContextDiagnostics(ApplicationReadyEvent event) {
    ConfigurableApplicationContext context = event.getApplicationContext();

    Map<String, Clock> clocks = context.getBeansOfType(Clock.class);
    Clock activeClock = context.getBean(Clock.class);

    long appBeansCount = Arrays.stream(context.getBeanDefinitionNames())
            .filter(name -> {
                Class<?> type = context.getType(name);
                return type != null && type.getPackageName().startsWith("com.example.booking");
            })
            .count();
```

<details>
<summary>🩺 <b>Показать разбор: жизненный цикл ApplicationReadyEvent и безопасный подсчёт бинов через getType()</b></summary>

1. **Почему выбран именно `ApplicationReadyEvent`:**
   Это финальное событие жизненного цикла запуска Spring Boot — оно публикуется только после создания всех синглтон-бинов, внедрения зависимостей и выполнения миграций Liquibase.
2. **Зачем проверять и `getBeansOfType(Clock.class)`, и `getBean(Clock.class)`:**
    * `getBeansOfType(Clock.class)` показывает оба зарегистрированных бина (`clock` из `AppConfig` и `mutableClock` из `TestClockConfig`).
    * `getBean(Clock.class)` подтверждает, что без `@Qualifier` побеждает именно `@Primary`-кандидат (`MutableClock`).
3. **Почему `context.getType(name)` лучше `context.getBean(name)` при фильтрации:**
   `context.getType(name)` определяет класс бина по его метаданным (`BeanDefinition`) без принудительного инстанцирования — это безопасно, даже если в проекте появятся `@Lazy`-бины с тяжёлой инициализацией.
4. **Связь с кэшированием контекста:**
   Благодаря кэшу `Spring TestContext Framework` эта сводка выводится в консоль ровно один раз при первом поднятии общего контекста, а не перед каждым тестовым классом.

</details>
