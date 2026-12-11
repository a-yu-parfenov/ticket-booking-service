# 🧪 Code Walkthrough: `BookingControllerWebMvcTest`

> **Исходный код:** [`BookingControllerWebMvcTest.java`](../../../src/test/java/com/example/booking/BookingControllerWebMvcTest.java)
> **Цель класса:** Проверить веб-слой (`BookingController`) изолированно от базы данных, Redis и Docker: маппинг URL, сериализацию/десериализацию JSON через Jackson, выбор стратегии из `Map<String, BookingStrategy>` и валидацию обязательного заголовка `Idempotency-Key`.

---

## 🔍 1. Пошаговый разбор кода

### Шаг 1. Срез веб-слоя (`@WebMvcTest`) и сборка `Map` из именованных `@MockBean`

```java
@WebMvcTest(BookingController.class)
class BookingControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean(name = "pessimisticStrategy")
    private BookingStrategy pessimisticStrategy;

    @MockBean(name = "optimisticStrategy")
    private BookingStrategy optimisticStrategy;

    @MockBean(name = "distributedLockStrategy")
    private BookingStrategy distributedLockStrategy;
```

<details>
<summary>🌐 <b>Показать разбор: как работает Web Slice в Spring Boot и эволюция @MockBean -> @MockitoBean</b></summary>

1. **Почему `@WebMvcTest` стартует за ~1–2 секунды (в отличие от `@SpringBootTest`):**
    * `@WebMvcTest(BookingController.class)` загружает только **веб-срез (Web Slice)**: `DispatcherServlet`, Jackson `ObjectMapper`, фильтры безопасности, обработчики исключений (`@ControllerAdvice`) и сам `BookingController`.
    * Сервисы (`@Service`), репозитории (`@Repository`), пул `HikariCP`, Liquibase и Testcontainers **не поднимаются**.
2. **Как работает внедрение `Map<String, BookingStrategy>` в тесте:**
    * Объявляя три поля `@MockBean(name = "...")`, мы регистрируем в тестовом `ApplicationContext` три мок-бина с нужными именами.
    * Spring DI автоматически собирает из них `Map<String, BookingStrategy>` и передаёт в конструктор `BookingController` — точно так же, как это происходит в реальном приложении.
3. **Нюанс версий Spring Boot (`@MockBean` vs `@MockitoBean`):**
    * В Spring Boot `3.3.x` используется `@MockBean` из `org.springframework.boot.test.mock.mockito`.
    * Начиная со **Spring Boot 3.4** (Spring Framework 6.2), `@MockBean` объявлена `@Deprecated` в пользу новой аннотации `@MockitoBean` из пакета `org.springframework.test.context.bean.override.mockito`.

</details>

---

### Шаг 2. Проверка HTTP-запросов, JSONPath и изоляции вызовов (`MockMvc`)

```java
mockMvc.perform(post("/api/v1/bookings")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("\$.id").value(100))
        .andExpect(jsonPath("\$.ticketId").value(10))
        .andExpect(jsonPath("\$.status").value("PENDING"));

verify(optimisticStrategy).book(10L, "user-1");
verifyNoInteractions(pessimisticStrategy, distributedLockStrategy);
```

```java
@Test
@DisplayName("POST /api/v1/bookings/{id}/pay -> возвращает 400 Bad Request, если отсутствует заголовок Idempotency-Key")
void shouldReturnBadRequestWhenIdempotencyKeyHeaderIsMissing() throws Exception {
    mockMvc.perform(post("/api/v1/bookings/{id}/pay", 100L))
            .andExpect(status().isBadRequest());

    verifyNoInteractions(paymentService);
}
```

<details>
<summary>🎯 <b>Показать разбор: что реально проверяет MockMvc без поднятия Tomcat</b></summary>

1. **Полный цикл `DispatcherServlet` без сетевого порта:**
   `MockMvc` не открывает реальный TCP-сокет Tomcat, но прогоняет запрос через весь стек Spring MVC: поиск контроллера по URL и HTTP-методу (`HandlerMapping`), проверку заголовков (`@RequestHeader`), десериализацию JSON в `BookingRequestDto` через `ObjectMapper`, вызов метода контроллера и сериализацию ответа обратно в JSON.
2. **Точечная проверка JSON-контракта (`jsonPath`):**
   Вместо хрупкого сравнения всей JSON-строки целиком `jsonPath("$.status").value("PENDING")` проверяет конкретные поля контракта API.
3. **Защита от скрытых побочных эффектов (`verifyNoInteractions`):**
    * Проверяем, что при выборе `"optimisticStrategy"` остальные две стратегии вообще не вызывались.
    * Проверяем, что при отсутствии обязательного заголовка `Idempotency-Key` Spring MVC сам отклоняет запрос со статусом `400 Bad Request` (`MissingRequestHeaderException`), не вызывая `PaymentService`.

</details>
