# ⚙️ Code Walkthrough: `AppConfig`

> **Исходный код:** [`AppConfig.java`](../../../src/main/java/com/example/booking/config/AppConfig.java)
> **Цель класса:** Настроить фундаментальную инфраструктуру Spring-приложения: строгий порядок вложенности AOP-прокси (`@EnableRetry` снаружи `@Transactional`), единый источник времени в UTC (`Clock`) и изолированный многопоточный планировщик фоновых задач (`TaskScheduler`).

---

## 🔍 1. Пошаговый разбор конфигурации

### Шаг 1. Приоритет AOP-прокси: `@EnableRetry(order = Ordered.LOWEST_PRECEDENCE - 1)`

```java
@Configuration
@EnableRetry(order = Ordered.LOWEST_PRECEDENCE - 1)
@EnableScheduling
public class AppConfig {
```

<details>
<summary>🧅 <b>Показать разбор: как Spring AOP определяет порядок прокси и почему здесь нужен - 1</b></summary>

1. **Принцип «матрёшки» в Spring AOP:**
   Меньшее числовое значение `order` означает **более внешний слой прокси**.
    * По умолчанию и у `@EnableRetry`, и у `@EnableTransactionManagement` стоит одинаковое значение `Ordered.LOWEST_PRECEDENCE` (`Integer.MAX_VALUE`).
    * При равенстве значений порядок зависит от порядка регистрации `BeanPostProcessor` в контексте (обычно `RetryConfiguration` регистрируется раньше `ProxyTransactionManagementConfiguration`).
2. **Классический вопрос на собеседовании Senior Java Developer:**
   *«Что произойдёт, если на `@EnableTransactionManagement(order = 1)` поставить высокий приоритет?»*
    * Транзакционный прокси станет **внешним**, а прокси ретраев — внутренним.
    * При выбросе `ObjectOptimisticLockingFailureException` все 4 попытки `@Retryable` будут крутиться **внутри одной уже сломанной транзакции** (`rollback-only`) с «отравленным» `Persistence Context` Hibernate (где закэширована старая версия сущности).
3. **Защитное решение:**
   Явное задание `order = Ordered.LOWEST_PRECEDENCE - 1` на `@EnableRetry` гарантирует, что прокси Spring Retry **всегда** оборачивает транзакцию снаружи — каждая повторная попытка открывает новую чистую транзакцию.

</details>

---

### Шаг 2. Единый источник времени в UTC (`Clock.systemUTC()`)

```java
@Bean
public Clock clock() {
    return Clock.systemUTC();
}
```

<details>
<summary>⏱️ <b>Показать разбор: системный вызов vDSO в Linux и «машина времени» для интеграционных тестов</b></summary>

1. **Зачем нужен бин `Clock`:**
   Вызовы `OffsetDateTime.now()` без аргументов привязывают код к часовому поясу ОС (`ZoneId.systemDefault()`) и лишают возможности управлять временем в тестах без `Thread.sleep()` или тяжёлого `Mockito.mockStatic`.
    * В продакшене `Clock.systemUTC()` гарантирует единый стандарт **UTC (`+00:00`)** на всех серверах.
    * В тестах (`TestClockConfig`) бин подменяется на `MutableClock`, позволяя перематывать время на `+5 минут` за 0 наносекунд.
2. **Что происходит под капотом JVM и ОС:**
    * `Clock.systemUTC()` возвращает легковесный потокобезопасный синглтон `SystemClock`, который обращается к `System.currentTimeMillis()`.
    * В Linux это выполняется через механизм **vDSO** (*virtual dynamic shared object*) прямо в пространстве пользователя (*user space*) без дорогостоящего переключения контекста в режим ядра (*kernel mode*).
    * При вызове `OffsetDateTime.now(clock)` не тратятся ресурсы на конвертацию локальных часовых поясов.
3. **Ловушка «забытого Clock»:**
   Если хотя бы в одном сервисе или джобе оставить голый `OffsetDateTime.now()`, в тестах возникнет рассинхрон между виртуальным временем теста и реальными часами машины.

</details>

---

### Шаг 3. Изолированный пул потоков планировщика (`ThreadPoolTaskScheduler`)

```java
@Bean
public TaskScheduler taskScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(4);
    scheduler.setThreadNamePrefix("booking-scheduler-");
    scheduler.initialize();
    return scheduler;
}
```

<details>
<summary>🧵 <b>Показать разбор: устройство DelayedWorkQueue, масштабирование в кластере и Java 21 Virtual Threads</b></summary>

1. **Проблема дефолтного планировщика Spring:**
   По умолчанию Spring создаёт для `@Scheduled` **однопоточный** планировщик (`poolSize = 1`). Если одна фоновая задача (например, `BookingExpirationJob`) задержится на 10 секунд под нагрузкой БД, все остальные `@Scheduled`-задачи встанут в очередь и опоздают.
2. **Как это работает под капотом:**
    * `ThreadPoolTaskScheduler` оборачивает стандартный `java.util.concurrent.ScheduledThreadPoolExecutor` на 4 потока (`booking-scheduler-1..4`).
    * Задачи хранятся в приоритетной куче `DelayedWorkQueue` (сложность вставки $O(\log N)$), а свободные потоки паркуются без нагрузки на CPU через `LockSupport.parkNanos()` до момента запуска ближайшей задачи.
    * Вызов `scheduler.initialize()` запускает внутренний пул потоков сразу при инициализации контекста Spring.
3. **Подводные камни и альтернативы:**
    * **Перекрытие одной задачи (*Overlapping*):** даже при пуле из 4 потоков конкретный `@Scheduled`-метод не запустится повторно, пока не завершится его предыдущий экземпляр. Для корректного завершения при остановке пода полезно также учитывать `scheduler.setWaitForTasksToCompleteOnShutdown(true)` (Graceful Shutdown).
    * **Кластерная конкуренция нескольких реплик:** `ThreadPoolTaskScheduler` управляет потоками только *внутри одного JVM-процесса*. При запуске нескольких инстансов приложения координация обеспечивается либо внешними библиотеками (ShedLock / Quartz), либо средствами самой БД — как в нашем `BookingExpirationJob` через `FOR UPDATE SKIP LOCKED`.
    * **Альтернатива в Java 21+ (Virtual Threads):** при включении `spring.threads.virtual.enabled=true` Spring Boot сам настраивает `SimpleAsyncTaskScheduler` на базе виртуальных потоков, делая ручной пул платформенных потоков необязательным.

</details>
