package com.example.booking;

import com.example.booking.controller.dto.BookingResponseDto;
import com.example.booking.entity.Booking;
import com.example.booking.entity.Event;
import com.example.booking.entity.Ticket;
import com.example.booking.entity.enums.BookingStatus;
import com.example.booking.entity.enums.TicketStatus;
import com.example.booking.job.BookingExpirationJob;
import com.example.booking.service.PaymentService;
import com.example.booking.service.strategy.BookingStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TicketRebookingLifecycleIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private Map<String, BookingStrategy> strategies;

    @Autowired
    private BookingExpirationJob bookingExpirationJob;

    @Autowired
    private PaymentService paymentService;

    @ParameterizedTest
    @ValueSource(strings = {"optimisticStrategy", "pessimisticStrategy", "distributedLockStrategy"})
    @DisplayName("Полный цикл: бронь -> истечение TTL -> возврат в продажу -> повторная бронь и оплата новым клиентом")
    void shouldAllowRebookingAndPaymentAfterPreviousBookingExpired(String strategyName) {
        BookingStrategy strategy = strategies.get(strategyName);

        // 1. Подготовка: создаём мероприятие и свободный билет (version == 0)
        Event event = eventRepository.save(Event.builder()
                .name("Rebooking Lifecycle Summit")
                .eventDate(OffsetDateTime.now().plusDays(20))
                .build());

        Ticket ticket = ticketRepository.save(Ticket.builder()
                .event(event)
                .seatNumber("FRONT-1")
                .price(new BigDecimal("6000.00"))
                .status(TicketStatus.AVAILABLE)
                .build());

        Long ticketId = ticket.getId();
        assertThat(ticket.getVersion()).isZero();

        // 2. Шаг 1: Пользователь А бронирует билет (AVAILABLE -> RESERVED)
        Booking firstBooking = strategy.book(ticketId, "user-A");
        assertThat(firstBooking.getStatus()).isEqualTo(BookingStatus.PENDING);

        Ticket reservedTicket = ticketRepository.findById(ticketId).orElseThrow();
        assertThat(reservedTicket.getStatus()).isEqualTo(TicketStatus.RESERVED);
        assertThat(reservedTicket.getVersion()).isEqualTo(1L);

        // 3. Шаг 2: Имитируем истечение срока оплаты первой брони и запускаем фоновую очистку
        firstBooking.setExpiresAt(OffsetDateTime.now().minusMinutes(1));
        bookingRepository.save(firstBooking);

        bookingExpirationJob.cleanupExpiredBookings();

        Booking expiredBooking = bookingRepository.findById(firstBooking.getId()).orElseThrow();
        Ticket releasedTicket = ticketRepository.findById(ticketId).orElseThrow();
        assertThat(expiredBooking.getStatus()).isEqualTo(BookingStatus.EXPIRED);
        assertThat(releasedTicket.getStatus()).isEqualTo(TicketStatus.AVAILABLE);
        assertThat(releasedTicket.getVersion()).isEqualTo(2L); // Версия выросла в нативном CTE!

        // 4. Шаг 3: Пользователь Б повторно бронирует этот же освободившийся билет
        Booking secondBooking = strategy.book(ticketId, "user-B");
        assertThat(secondBooking.getId()).isNotEqualTo(firstBooking.getId());
        assertThat(secondBooking.getStatus()).isEqualTo(BookingStatus.PENDING);

        Ticket reReservedTicket = ticketRepository.findById(ticketId).orElseThrow();
        assertThat(reReservedTicket.getStatus()).isEqualTo(TicketStatus.RESERVED);
        assertThat(reReservedTicket.getVersion()).isEqualTo(3L);

        // 5. Шаг 4: Пользователь Б успешно оплачивает свою бронь
        BookingResponseDto paidDto = paymentService.payBooking(secondBooking.getId(), UUID.randomUUID().toString());
        assertThat(paidDto.status()).isEqualTo(BookingStatus.PAID.name());

        Ticket soldTicket = ticketRepository.findById(ticketId).orElseThrow();
        assertThat(soldTicket.getStatus()).isEqualTo(TicketStatus.SOLD);
        assertThat(soldTicket.getVersion()).isEqualTo(4L);

        // Итого в таблице bookings хранятся обе записи (история отмены + актуальная оплата)
        assertThat(bookingRepository.count()).isEqualTo(2L);
    }
}
