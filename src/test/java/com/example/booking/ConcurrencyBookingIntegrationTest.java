package com.example.booking;

import com.example.booking.controller.dto.BookingResponseDto;
import com.example.booking.entity.*;
import com.example.booking.entity.enums.*;
import com.example.booking.job.BookingExpirationJob;
import com.example.booking.service.PaymentService;
import com.example.booking.service.strategy.BookingStrategy;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

// Архитектурный разбор конкурентных интеграционных тестов: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md
@TestPropertySource(properties = "spring.liquibase.contexts=test")
class ConcurrencyBookingIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private Map<String, BookingStrategy> strategies;
    @Autowired
    private PaymentService paymentService;
    @Autowired
    private BookingExpirationJob bookingExpirationJob;
    @SpyBean
    private TransactionTemplate transactionTemplate;

    // Разбор (механика 3 барьеров CountDownLatch и пул HikariCP): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md#сценарий-1-гонка-20-потоков-за-1-билет-parameterizedtest--3-барьера-countdownlatch
    @ParameterizedTest
    @ValueSource(strings = {"optimisticStrategy", "pessimisticStrategy", "distributedLockStrategy"})
    void shouldBookOnlyOneTicketWhen20ThreadsCompeteConcurrently(String strategyName) throws InterruptedException {
        Event event = eventRepository.save(Event.builder()
                .name("Highload Java Meetup")
                .eventDate(OffsetDateTime.now(clock).plusDays(7))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("VIP-1")
                .price(BigDecimal.valueOf(5000))
                .status(TicketStatus.AVAILABLE)
                .build());

        Long ticketId = ticket.getId();
        BookingStrategy strategy = strategies.get(strategyName);

        int threadCount = 20;
        ExecutorService executorService = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        AtomicInteger successfulBookings = new AtomicInteger(0);
        AtomicInteger failedBookings = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            final String userId = "user-" + i;
            executorService.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    strategy.book(ticketId, userId);
                    successfulBookings.incrementAndGet();
                } catch (Exception e) {
                    failedBookings.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown();
        doneLatch.await(15, TimeUnit.SECONDS);
        executorService.shutdown();

        assertEquals(1, successfulBookings.get(), "Успешной должна быть ровно 1 бронь");
        assertEquals(threadCount - 1, failedBookings.get(), "Остальные 19 потоков должны получить отказ");
        assertEquals(1, bookingRepository.count(), "В таблице bookings должна быть ровно 1 запись");

        Ticket finalTicket = ticketRepository.findById(ticketId).orElseThrow();
        assertEquals(TicketStatus.RESERVED, finalTicket.getStatus(), "Билет должен перейти в статус RESERVED");
    }

    // Разбор (последовательный идемпотентный ретрай SET NX -> COMPLETED): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md#сценарий-2-последовательный-идемпотентный-ретрай-оплаты-set-nx--completed
    @Test
    void shouldHandleIdempotentPaymentSafelyOnDuplicateRequests() {
        // 1. Подготовка: создаем мероприятие, билет и активную бронь
        Event event = eventRepository.save(Event.builder()
                .name("Spring Boot Conf")
                .eventDate(OffsetDateTime.now(clock).plusDays(14))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("B-12")
                .price(BigDecimal.valueOf(3000))
                .status(TicketStatus.RESERVED)
                .build());

        Booking booking = bookingRepository.save(Booking.builder()
                .ticket(ticket)
                .userId("user-42")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
                .build());

        String idempotencyKey = UUID.randomUUID().toString();

        // 2. Первый запрос на оплату — должен перевести статусы в PAID и SOLD
        BookingResponseDto firstResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
        assertEquals(BookingStatus.PAID.name(), firstResponse.status());

        // 3. Повторный запрос с ТЕМ ЖЕ ключом идемпотентности — не должен падать с ошибкой и должен вернуть тот же результат
        BookingResponseDto secondResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
        assertEquals(firstResponse.id(), secondResponse.id());
        assertEquals(BookingStatus.PAID.name(), secondResponse.status());

        // 4. Проверяем итоговое состояние в БД
        Ticket soldTicket = ticketRepository.findById(ticket.getId()).orElseThrow();
        assertEquals(TicketStatus.SOLD, soldTicket.getStatus());
    }

    // Разбор (детерминированная гонка со @SpyBean и CountDownLatch): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md#сценарий-3-детерминированная-гонка-двух-потоков-со-spybean-processing
    @Test
    void shouldRejectConcurrentDuplicatePaymentWhileFirstIsInProgress() throws Exception {
        // 1. Подготовка данных в БД
        Event event = eventRepository.save(Event.builder()
                .name("Highload Concurrency Conf")
                .eventDate(OffsetDateTime.now(clock).plusDays(10))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("A-1")
                .price(BigDecimal.valueOf(4500))
                .status(TicketStatus.RESERVED)
                .build());

        Booking booking = bookingRepository.save(Booking.builder()
                .ticket(ticket)
                .userId("user-99")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
                .build());

        Long bookingId = booking.getId();
        String idempotencyKey = UUID.randomUUID().toString();

        CountDownLatch inTransactionLatch = new CountDownLatch(1);
        CountDownLatch releaseFirstThreadLatch = new CountDownLatch(1);

        // Настраиваем Spy: при первом вызове findByIdWithLock замораживаем Поток №1 внутри транзакции
        doAnswer(invocation -> {
            inTransactionLatch.countDown(); // Ключ в Redis уже в статусе PROCESSING!
            boolean released = releaseFirstThreadLatch.await(10, TimeUnit.SECONDS);
            assertTrue(released, "Таймаут ожидания освобождения первого потока");
            return invocation.callRealMethod();
        }).when(transactionTemplate).execute(any());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // 2. Запускаем Поток №1 (он захватит ключ в Redis и встанет на паузу внутри транзакции)
            Future<BookingResponseDto> firstRequestFuture = executor.submit(
                    () -> paymentService.payBooking(bookingId, idempotencyKey)
            );

            // Ждём, пока Поток №1 гарантированно дойдёт до БД (статус в Redis == "PROCESSING")
            assertTrue(inTransactionLatch.await(10, TimeUnit.SECONDS), "Первый поток не дошёл до транзакции");

            // 3. Запускаем Поток №2 с ТЕМ ЖЕ idempotencyKey, пока первый ещё в процессе
            Future<BookingResponseDto> secondRequestFuture = executor.submit(
                    () -> paymentService.payBooking(bookingId, idempotencyKey)
            );

            // Второй поток должен мгновенно упасть с ExecutionException, внутри которого IllegalStateException
            ExecutionException thrown = assertThrows(
                    ExecutionException.class,
                    () -> secondRequestFuture.get(5, TimeUnit.SECONDS)
            );
            assertInstanceOf(IllegalStateException.class, thrown.getCause());
            assertEquals("Payment is already in progress", thrown.getCause().getMessage());

            // 4. Отпускаем Поток №1 — он должен штатно завершить оплату
            releaseFirstThreadLatch.countDown();
            BookingResponseDto firstResponse = firstRequestFuture.get(10, TimeUnit.SECONDS);
            assertEquals(BookingStatus.PAID.name(), firstResponse.status());

            // 5. Проверяем, что итоговое состояние в БД полностью консистентно
            Ticket finalTicket = ticketRepository.findById(ticket.getId()).orElseThrow();
            assertEquals(TicketStatus.SOLD, finalTicket.getStatus());
        } finally {
            // Обязательно сбрасываем Spy после теста, чтобы не затронуть другие @Test методы в классе!
            reset(transactionTemplate);
            executor.shutdownNow();
        }
    }

    // Разбор (честная Black-Box гонка двух потоков без моков): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md#сценарий-4-честная-гонка-двух-потоков-без-моков-black-box-тест-на-двойной-клик
    @Test
    void shouldRejectConcurrentDuplicatePaymentWithoutMocks() throws InterruptedException {
        // 1. Подготовка данных в БД
        Event event = eventRepository.save(Event.builder()
                .name("Zero-Mock Concurrency Conf")
                .eventDate(OffsetDateTime.now(clock).plusDays(10))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("C-7")
                .price(BigDecimal.valueOf(3500))
                .status(TicketStatus.RESERVED)
                .build());

        Booking booking = bookingRepository.save(Booking.builder()
                .ticket(ticket)
                .userId("user-77")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
                .build());

        Long bookingId = booking.getId();
        String idempotencyKey = UUID.randomUUID().toString();

        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        List<BookingResponseDto> successResponses = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        // 2. Запускаем 2 конкурирующих потока с одним и тем же idempotencyKey
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    BookingResponseDto response = paymentService.payBooking(bookingId, idempotencyKey);
                    successResponses.add(response);
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        try {
            assertTrue(readyLatch.await(5, TimeUnit.SECONDS), "Потоки не успели подготовиться к старту");
            startLatch.countDown(); // Одновременный выстрел!
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS), "Потоки не успели завершиться за 10 секунд");
        } finally {
            executor.shutdownNow();
        }

        // 3. Проверяем результаты гонки: 1 успех и 1 отказ "Payment is already in progress"
        assertEquals(1, successResponses.size(), "Ровно один поток должен успешно завершить оплату");
        assertEquals(BookingStatus.PAID.name(), successResponses.get(0).status());

        assertEquals(1, errors.size(), "Второй поток должен получить отказ, так как оплата уже идёт");
        assertInstanceOf(IllegalStateException.class, errors.get(0));
        assertEquals("Payment is already in progress", errors.get(0).getMessage());

        // 4. Проверяем итоговое состояние в PostgreSQL
        Ticket finalTicket = ticketRepository.findById(ticket.getId()).orElseThrow();
        assertEquals(TicketStatus.SOLD, finalTicket.getStatus());

        Booking finalBooking = bookingRepository.findById(bookingId).orElseThrow();
        assertEquals(BookingStatus.PAID, finalBooking.getStatus());
    }

    // Разбор (проверка фоновой очистки и роль clearAutomatically = true): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/concurrency-booking-integration-test.md#сценарий-5-проверка-фоновой-очистки-bookingexpirationjob-и-clearautomatically--true
    @Test
    void shouldReleaseExpiredBookingsAndMakeTicketsAvailableAgain() {
        // 1. Подготовка: создаем 1 просроченную бронь и 1 актуальную бронь
        Event event = eventRepository.save(Event.builder()
                .name("Rock Festival")
                .eventDate(OffsetDateTime.now(clock).plusDays(30))
                .build());

        Ticket expiredTicket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("FAN-1")
                .price(BigDecimal.valueOf(2500))
                .status(TicketStatus.RESERVED)
                .build());

        Ticket activeTicket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("FAN-2")
                .price(BigDecimal.valueOf(2500))
                .status(TicketStatus.RESERVED)
                .build());

        Booking expiredBooking = bookingRepository.save(Booking.builder()
                .ticket(expiredTicket)
                .userId("slow-user")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock).minusMinutes(10))
                .expiresAt(OffsetDateTime.now(clock).minusMinutes(5)) // Время истекло 5 минут назад
                .build());

        Booking activeBooking = bookingRepository.save(Booking.builder()
                .ticket(activeTicket)
                .userId("fast-user")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5)) // Еще есть 5 минут на оплату
                .build());

        // 2. Вызываем метод фоновой джобы напрямую (не ждем таймер @Scheduled в тесте)
        bookingExpirationJob.cleanupExpiredBookings();
        // 3. Проверяем, что просроченная бронь отменилась, а билет вернулся в AVAILABLE
        Booking updatedExpiredBooking = bookingRepository.findById(expiredBooking.getId()).orElseThrow();
        Ticket updatedExpiredTicket = ticketRepository.findById(expiredTicket.getId()).orElseThrow();
        assertEquals(BookingStatus.EXPIRED, updatedExpiredBooking.getStatus());
        assertEquals(TicketStatus.AVAILABLE, updatedExpiredTicket.getStatus());
        // 4. Проверяем, что активная бронь не пострадала
        Booking updatedActiveBooking = bookingRepository.findById(activeBooking.getId()).orElseThrow();
        Ticket updatedActiveTicket = ticketRepository.findById(activeTicket.getId()).orElseThrow();
        assertEquals(BookingStatus.PENDING, updatedActiveBooking.getStatus());
        assertEquals(TicketStatus.RESERVED, updatedActiveTicket.getStatus());
    }
}