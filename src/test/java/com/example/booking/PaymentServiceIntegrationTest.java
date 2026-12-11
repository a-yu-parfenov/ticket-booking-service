package com.example.booking;

import com.example.booking.controller.dto.BookingResponseDto;
import com.example.booking.entity.Booking;
import com.example.booking.entity.Event;
import com.example.booking.entity.Ticket;
import com.example.booking.entity.enums.BookingStatus;
import com.example.booking.entity.enums.TicketStatus;
import com.example.booking.service.PaymentService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.concurrent.TimeUnit;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Архитектурный разбор интеграционных тестов платёжного контура: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md
class PaymentServiceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private PaymentService paymentService;

    // Разбор (сквозной Happy Path: агрегат в PostgreSQL и финализация COMPLETED в Redis): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md#сценарий-1-сквозной-happy-path-booking---paid-ticket---sold-redis---completed
    @Test
    @DisplayName("1. Успешная оплата: статус брони -> PAID, статус билета -> SOLD, ключ в Redis -> COMPLETED")
    void shouldPayBookingSuccessfully() {
        Booking booking = createTestBooking(OffsetDateTime.now(clock).plusMinutes(5));
        String idempotencyKey = UUID.randomUUID().toString();

        BookingResponseDto response = paymentService.payBooking(booking.getId(), idempotencyKey);

        assertThat(response.status()).isEqualTo(BookingStatus.PAID.name());

        Booking updatedBooking = bookingRepository.findById(booking.getId()).orElseThrow();
        Ticket updatedTicket = ticketRepository.findById(booking.getTicket().getId()).orElseThrow();

        assertThat(updatedBooking.getStatus()).isEqualTo(BookingStatus.PAID);
        assertThat(updatedTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
        assertThat(redisTemplate.opsForValue().get("idempotency:payment:" + idempotencyKey))
                .isEqualTo("COMPLETED");
    }

    // Разбор (ленивая проверка TTL в «сером окне» до запуска фоновой джобы): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md#сценарий-2-ленивая-проверка-ttl-в-сером-окне-до-запуска-фоновой-джобы-defense-in-depth
    @Test
    @DisplayName("2. Защита на лету (без доверия джобе): отказ в оплате, если TTL истек, даже при статусе PENDING")
    void shouldRejectPaymentWhenBookingExpiredEvenIfJobHasNotRunYet() {
        // Бронь в статусе PENDING, но expiresAt уже в прошлом
        Booking expiredBooking = createTestBooking(OffsetDateTime.now(clock).minusSeconds(10));
        String idempotencyKey = UUID.randomUUID().toString();

        assertThatThrownBy(() -> paymentService.payBooking(expiredBooking.getId(), idempotencyKey))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("expired");

        // Проверяем, что статус не изменился, а ключ из Redis удален (catch-блок отработал)
        Booking unchangedBooking = bookingRepository.findById(expiredBooking.getId()).orElseThrow();
        Ticket unchangedTicket = ticketRepository.findById(expiredBooking.getTicket().getId()).orElseThrow();

        assertThat(unchangedBooking.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(unchangedTicket.getStatus()).isEqualTo(TicketStatus.RESERVED);
        assertThat(redisTemplate.hasKey("idempotency:payment:" + idempotencyKey)).isFalse();
    }

    // Разбор (последовательный ретрай COMPLETED и защита от LazyInitializationException): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md#сценарий-3-последовательный-идемпотентный-ретрай-completed--join-fetch-без-транзакции
    @Test
    @DisplayName("3. Идемпотентность: повторный запрос с тем же Idempotency-Key возвращает результат без ошибки")
    void shouldReturnExistingPaidBookingOnDuplicateIdempotencyKey() {
        Booking booking = createTestBooking(OffsetDateTime.now(clock).plusMinutes(5));
        String idempotencyKey = UUID.randomUUID().toString();

        // Первый запрос — реальная оплата
        BookingResponseDto firstResponse = paymentService.payBooking(booking.getId(), idempotencyKey);
        // Второй запрос (сетевой ретрай клиента) — должен вернуть тот же результат
        BookingResponseDto secondResponse = paymentService.payBooking(booking.getId(), idempotencyKey);

        assertThat(firstResponse.id()).isEqualTo(secondResponse.id());
        assertThat(secondResponse.status()).isEqualTo(BookingStatus.PAID.name());
    }

    // Разбор (шквальный двойной клик 10 потоков, математика successCount >= 1 и List<Future>): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md#сценарий-4-многопоточный-двойной-клик-10-потоков-с-одним-idempotency-key
    @Test
    @DisplayName("4. Многопоточный двойной клик: 10 потоков с одним Idempotency-Key -> строго 1 успешная транзакция")
    void shouldHandleConcurrentDuplicatePaymentRequestsSafely() throws Exception {
        Booking booking = createTestBooking(OffsetDateTime.now(clock).plusMinutes(5));
        String sharedIdempotencyKey = UUID.randomUUID().toString();

        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger inProgressRejectCount = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit((Callable<Void>) () -> {
                    readyLatch.countDown();
                    startLatch.await(); // Одновременный старт всех 10 потоков
                    try {
                        BookingResponseDto dto = paymentService.payBooking(booking.getId(), sharedIdempotencyKey);
                        if (BookingStatus.PAID.name().equals(dto.status())) {
                            successCount.incrementAndGet();
                        }
                    } catch (IllegalStateException ex) {
                        if (ex.getMessage().contains("already in progress")) {
                            inProgressRejectCount.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                }));
            }

            readyLatch.await(5, TimeUnit.SECONDS);
            startLatch.countDown();

            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        System.out.println("=========================================");
        System.out.println("Concurrent payment threads: " + threads);
        System.out.println("Succeeded (200 OK):         " + successCount.get());
        System.out.println("Blocked as in-progress:     " + inProgressRejectCount.get());
        System.out.println("=========================================");

        assertThat(successCount.get()).isGreaterThanOrEqualTo(1);
        assertThat(successCount.get() + inProgressRejectCount.get()).isEqualTo(threads);

        Booking finalBooking = bookingRepository.findById(booking.getId()).orElseThrow();
        Ticket finalTicket = ticketRepository.findById(booking.getTicket().getId()).orElseThrow();

        assertThat(finalBooking.getStatus()).isEqualTo(BookingStatus.PAID);
        assertThat(finalTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
    }

    // Разбор (самовосстановление: откат ключа при ошибке БД и повторная оплата): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-service-integration-test.md#сценарий-5-самовосстановление-откат-ключа-при-ошибке-бд-и-повторная-оплата-тем-же-ключом
    @Test
    @DisplayName("5. Откат ключа идемпотентности при ошибке: ключ удаляется из Redis и позволяет повторить оплату")
    void shouldRollbackIdempotencyKeyOnFailureAndAllowSubsequentRetryWithSameKey() {
        String sharedIdempotencyKey = UUID.randomUUID().toString();
        String redisKey = "idempotency:payment:" + sharedIdempotencyKey;
        Long nonExistentBookingId = 999_999L;

        // 1. Первая попытка падает с ошибкой внутри транзакции (бронь не найдена)
        assertThatThrownBy(() -> paymentService.payBooking(nonExistentBookingId, sharedIdempotencyKey))
                .isInstanceOf(EntityNotFoundException.class);

        // Проверяем, что блок catch удалил ключ из Redis (он не застрял в "PROCESSING")
        assertThat(redisTemplate.hasKey(redisKey)).isFalse();

        // 2. Повторная попытка с ТЕМ ЖЕ idempotencyKey для уже валидной брони должна пройти успешно!
        Booking validBooking = createTestBooking(OffsetDateTime.now(clock).plusMinutes(5));
        BookingResponseDto response = paymentService.payBooking(validBooking.getId(), sharedIdempotencyKey);

        assertThat(response.status()).isEqualTo(BookingStatus.PAID.name());
        assertThat(redisTemplate.opsForValue().get(redisKey)).isEqualTo("COMPLETED");

        Ticket soldTicket = ticketRepository.findById(validBooking.getTicket().getId()).orElseThrow();
        assertThat(soldTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
    }

    private Booking createTestBooking(OffsetDateTime expiresAt) {
        Event event = eventRepository.save(Event.builder()
                .name("Java Highload Meetup")
                .eventDate(OffsetDateTime.now(clock).plusDays(7))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("VIP-1")
                .price(new BigDecimal("5000.00"))
                .status(TicketStatus.RESERVED)
                .build());

        return bookingRepository.save(Booking.builder()
                .ticket(ticket)
                .userId("user-42")
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock).minusMinutes(1))
                .expiresAt(expiresAt)
                .build());
    }
}
