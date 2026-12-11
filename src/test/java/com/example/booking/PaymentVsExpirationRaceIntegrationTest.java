package com.example.booking;

import com.example.booking.config.TestClockConfig;
import com.example.booking.entity.Booking;
import com.example.booking.entity.Event;
import com.example.booking.entity.Ticket;
import com.example.booking.entity.enums.BookingStatus;
import com.example.booking.entity.enums.TicketStatus;
import com.example.booking.job.BookingExpirationJob;
import com.example.booking.service.PaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

// Архитектурный разбор гонки на границе TTL: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-vs-expiration-race-test.md
class PaymentVsExpirationRaceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private BookingExpirationJob bookingExpirationJob;

    // Разбор (управляемая гонка 20 раундов с MutableClock и инвариант агрегата): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-vs-expiration-race-test.md#шаг-1-управляемая-гонка-на-20-раундов-с-помощью-mutableclock
    @Test
    @DisplayName("Гонка на границе TTL (20 раундов): PaymentService vs BookingExpirationJob без рассинхронизации статусов")
    void shouldMaintainStrictConsistencyWhenPaymentAndExpirationJobRace() throws Exception {
        int rounds = 20;
        AtomicInteger paymentWonCount = new AtomicInteger(0);
        AtomicInteger expirationWonCount = new AtomicInteger(0);

        Event event = eventRepository.save(Event.builder()
                .name("Boundary Race Concert")
                .eventDate(OffsetDateTime.now(clock).plusDays(15))
                .build());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 1; round <= rounds; round++) {
                final int currentRound = round;
                clock.setInstant(TestClockConfig.DEFAULT_TEST_INSTANT);

                // Создаём билет и бронь на самой границе истечения срока (через 1 с)
                Ticket ticket = ticketRepository.save(Ticket.builder()
                        .event(event)
                        .seatNumber("RACE-" + round)
                        .price(new BigDecimal("4000.00"))
                        .status(TicketStatus.RESERVED)
                        .build());

                Booking booking = bookingRepository.save(Booking.builder()
                        .ticket(ticket)
                        .userId("racer-" + round)
                        .status(BookingStatus.PENDING)
                        .createdAt(OffsetDateTime.now(clock).minusMinutes(5))
                        .expiresAt(OffsetDateTime.now(clock).plusSeconds(1)) // Запас 1 сек от замороженного времени
                        .build());

                Long bookingId = booking.getId();
                Long ticketId = ticket.getId();
                String idempotencyKey = UUID.randomUUID().toString();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                // Поток 1: Пользователь жмёт "Оплатить" в последнюю миллисекунду
                Future<Boolean> paymentFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await();
                    try {
                        paymentService.payBooking(bookingId, idempotencyKey);
                        return true; // Оплата прошла
                    } catch (IllegalStateException ex) {
                        // Штатный отказ, если бронь успела протухнуть или её уже отменила джоба
                        assertThat(ex.getMessage()).contains("expired or invalid");
                        return false;
                    }
                });

                // Поток 2: Фоновая джоба очистки
                Future<Void> jobFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await();

                    if (currentRound % 2 == 0) {
                        // В чётных раундах переводим часы ДО запуска джобы — победит ExpirationJob!
                        clock.add(java.time.Duration.ofSeconds(2));
                    } else {
                        // В нечётных раундах даём микрофору оплате (10 мс), чтобы она вошла в транзакцию ДО истечения TTL,
                        // а затем переводим часы, чтобы джоба ударила прямо в заблокированную строку (FOR UPDATE SKIP LOCKED)!
                        Thread.sleep(10);
                        clock.add(java.time.Duration.ofSeconds(2));
                    }

                    bookingExpirationJob.cleanupExpiredBookings();
                    return null;
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                boolean paymentSucceeded = paymentFuture.get(10, TimeUnit.SECONDS);
                jobFuture.get(10, TimeUnit.SECONDS);

                // На случай, если джоба сработала за 1 мс ДО expiresAt, дочищаем хвост, чтобы проверить финал
                if (!paymentSucceeded) {
                    bookingExpirationJob.cleanupExpiredBookings();
                }

                // Разбор (проверка строгого инварианта PAID+SOLD vs EXPIRED+AVAILABLE): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/payment-vs-expiration-race-test.md#шаг-2-проверка-жёсткого-инварианта-агрегата-booking--ticket--redis
                Booking finalBooking = bookingRepository.findById(bookingId).orElseThrow();
                Ticket finalTicket = ticketRepository.findById(ticketId).orElseThrow();

                if (paymentSucceeded) {
                    paymentWonCount.incrementAndGet();
                    assertThat(finalBooking.getStatus())
                            .as("Раунд %d: если оплата прошла, бронь обязана быть PAID", round)
                            .isEqualTo(BookingStatus.PAID);
                    assertThat(finalTicket.getStatus())
                            .as("Раунд %d: если оплата прошла, билет обязан быть SOLD", round)
                            .isEqualTo(TicketStatus.SOLD);
                    assertThat(redisTemplate.opsForValue().get("idempotency:payment:" + idempotencyKey))
                            .isEqualTo("COMPLETED");
                } else {
                    expirationWonCount.incrementAndGet();
                    assertThat(finalBooking.getStatus())
                            .as("Раунд %d: если оплата отклонена, бронь обязана быть EXPIRED", round)
                            .isEqualTo(BookingStatus.EXPIRED);
                    assertThat(finalTicket.getStatus())
                            .as("Раунд %d: если оплата отклонена, билет обязан вернуться в AVAILABLE", round)
                            .isEqualTo(TicketStatus.AVAILABLE);
                    assertThat(redisTemplate.hasKey("idempotency:payment:" + idempotencyKey))
                            .as("Раунд %d: при отклонении оплаты ключ идемпотентности должен быть удалён", round)
                            .isFalse();
                }
            }
        } finally {
            executor.shutdownNow();
        }

        System.out.println("=========================================");
        System.out.println("Boundary race rounds completed: " + rounds);
        System.out.println("Payment won (PAID + SOLD):      " + paymentWonCount.get());
        System.out.println("Expiration won (EXPIRED+AVAIL): " + expirationWonCount.get());
        System.out.println("=========================================");

        assertThat(paymentWonCount.get()).as("Оплата должна победить хотя бы в части раундов").isPositive();
        assertThat(expirationWonCount.get()).as("Джоба очистки должна победить хотя бы в части раундов").isPositive();
    }
}
