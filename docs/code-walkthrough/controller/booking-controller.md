# 🌐 Code Walkthrough: `BookingController`

> **Исходный код:** [`BookingController.java`](../../../src/main/java/com/example/booking/controller/BookingController.java)
> **Цель класса:** Предоставить REST API для просмотра билетов, конкурентного бронирования с динамическим выбором стратегии (`Optimistic`, `Pessimistic`, `Distributed Lock`) и идемпотентной оплаты через HTTP-заголовок `Idempotency-Key`.

---

## 🔍 1. Пошаговый разбор кода

### Шаг 1. Динамический выбор алгоритма: паттерн Strategy через `Map<String, BookingStrategy>`

```java
private final Map<String, BookingStrategy> strategies;
```

```java
String strategyKey = request.strategy() != null ? request.strategy() : "pessimisticStrategy";
BookingStrategy strategy = strategies.get(strategyKey);
if (strategy == null) {
    throw new IllegalArgumentException("Unknown booking strategy: " + strategyKey);
}
```

<details>
<summary>🧩 <b>Показать разбор: как Spring DI собирает Map бинов, подводные камни и альтернатива с Enum</b></summary>

1. **Какую проблему решаем:**
   Избавляемся от громоздких конструкций `if-else` / `switch` в контроллере и соблюдаем принцип **Open-Closed (OCP)**: чтобы добавить новую стратегию бронирования, достаточно создать новый `@Service`-бин, реализующий `BookingStrategy`, не меняя код контроллера.
2. **Как это работает под капотом (Spring DI):**
    * При создании бина `BookingController` Spring видит в конструкторе зависимость `Map<String, BookingStrategy>`.
    * Контейнер находит в `ApplicationContext` все бины, реализующие интерфейс `BookingStrategy`, и автоматически собирает мапу, где **ключ** — имя бина из `@Service("...")`, а **значение** — экземпляр сервиса (обычно уже обёрнутый в CGLIB-прокси для `@Transactional` или `@Retryable`).
3. **Подводные камни и типобезопасная альтернатива:**
    * *Подводный камень:* если забыть явно указать имя бина в `@Service("...")`, Spring сгенерирует его по имени класса (`"optimisticBookingStrategy"`), и запрос клиента с коротким ключом `"optimisticStrategy"` не найдёт стратегию.
    * *Альтернатива с `Enum` (строгая типизация вместо строк):* внедрить `List<BookingStrategy>`, добавить в интерфейс метод `BookingStrategyType getType()` и собрать `EnumMap<BookingStrategyType, BookingStrategy>` в `@PostConstruct` (или через `@Configuration`). Это полностью убирает «магические строки» и проверяет ключи на этапе компиляции.

</details>

---

### Шаг 2. Чтение списка билетов без `LazyInitializationException` и `N+1` (`getAllTickets`)

```java
public record TicketViewDto(Long id, String eventName, String seatNumber, java.math.BigDecimal price, String status) {}

@GetMapping("/tickets")
public List<TicketViewDto> getAllTickets() {
    return ticketRepository.findAllWithEventOrderByIdAsc().stream()
            .map(t -> new TicketViewDto(
                    t.getId(),
                    t.getEvent().getName(),
                    t.getSeatNumber(),
                    t.getPrice(),
                    t.getStatus().name()
            ))
            .toList();
}
```

<details>
<summary>⚡ <b>Показать разбор: связь с open-in-view: false, Java Record и вызов репозитория из контроллера</b></summary>

1. **Защита от `LazyInitializationException` и `N+1`:**
    * В `application.yml` отключён антипаттерн Open Session in View (`spring.jpa.open-in-view: false`), поэтому Hibernate-сессия закрывается сразу после выхода из метода репозитория.
    * В методе `getAllTickets()` мы обращаемся к ленивой связи `t.getEvent().getName()`. Благодаря использованию `findAllWithEventOrderByIdAsc()` (где прописан `JOIN FETCH t.event`) все билеты и названия мероприятий загружаются **одним SQL-запросом** без `N+1` и без падения по закрытой сессии.
2. **Почему для DTO выбран Java `record`:**
    * `record` (Java 16+) — неизменяемый (*immutable*) носитель данных без бойлерплейт-кода (`getters`, `equals`, `hashCode`, `toString`), который Jackson умеет сериализовать в JSON из коробки.
3. **Архитектурный компромисс (прямой вызов `TicketRepository` из контроллера):**
    * Для простого read-only эндпоинта (получить список для UI) прямое обращение к репозиторию избавляет от лишнего слоя-прокладки (*pass-through service*). В крупных проектах такие запросы выделяют в отдельный `TicketQueryService` (разделение на Command и Query модели по принципу CQRS).

</details>

---

### Шаг 3. REST-семантика и идемпотентность через HTTP-заголовок (`Idempotency-Key`)

```java
@PostMapping
public ResponseEntity<BookingResponseDto> createBooking(@RequestBody BookingRequestDto request) {
    // ...
    Booking booking = strategy.book(request.ticketId(), request.userId());
    return ResponseEntity.status(HttpStatus.CREATED).body(BookingResponseDto.from(booking));
}

@PostMapping("/{id}/pay")
public ResponseEntity<BookingResponseDto> payBooking(
        @PathVariable Long id,
        @RequestHeader("Idempotency-Key") String idempotencyKey) {
    return ResponseEntity.ok(paymentService.payBooking(id, idempotencyKey));
}
```

<details>
<summary>💳 <b>Показать разбор: HTTP-статусы (201 vs 200) и стандарт передачи Idempotency-Key</b></summary>

1. **Корректные HTTP-статусы:**
    * `POST /api/v1/bookings` создаёт новый ресурс (бронь) и возвращает **`201 Created`**.
    * `POST /api/v1/bookings/{id}/pay` выполняет действие над уже существующим ресурсом (переводит статус в `PAID`) и возвращает **`200 OK`**.
2. **Почему `Idempotency-Key` передаётся в HTTP-заголовке (`@RequestHeader`), а не в теле JSON:**
    * Это общепринятый отраслевой стандарт (Stripe, Adyen, IETF draft `Idempotency-Key HTTP Header Field`): ключ идемпотентности относится к **метаданным транспортного уровня** (повторной доставке запроса), а не к бизнес-модели платежа.
    * Это позволяет API Gateway, балансировщикам и фильтрам логирования отслеживать ретраи на уровне заголовков, не парся тело JSON-запроса.

</details>
