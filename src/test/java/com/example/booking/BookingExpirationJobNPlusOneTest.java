package com.example.booking;

import com.example.booking.entity.Booking;
import com.example.booking.entity.Event;
import com.example.booking.entity.Ticket;
import com.example.booking.entity.enums.BookingStatus;
import com.example.booking.entity.enums.TicketStatus;
import com.example.booking.job.BookingExpirationJob;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Архитектурный разбор регрессионного теста против N+1: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-expiration-n-plus-one-test.md
class BookingExpirationJobNPlusOneTest extends AbstractIntegrationTest {

    @Autowired
    private BookingExpirationJob bookingExpirationJob;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    // Разбор (аудит SQL через Hibernate Statistics, сравнение 16 vs 1 и контроль @Version): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-expiration-n-plus-one-test.md#шаг-1-подсчёт-реальных-sql-запросов-через-hibernate-statistics
    @Test
    @DisplayName("Ожидание отсутствия N+1 в BookingExpirationJob: подсчет реальных SQL-запросов через Hibernate Statistics")
    void shouldCleanExpiredBookingsInSingleQueryWithoutNPlusOne() {
        // 1. Создаем мероприятие
        Event event = eventRepository.save(Event.builder()
                .name("Highload Java Conf 2026")
                .eventDate(OffsetDateTime.now(clock).plusDays(10))
                .build());

        // 2. Создаем 5 забронированных билетов и 5 ПРОСРОЧЕННЫХ броней
        int expiredCount = 5;
        OffsetDateTime now = OffsetDateTime.now(clock);

        for (int i = 1; i <= expiredCount; i++) {
            Ticket ticket = ticketRepository.save(Ticket.builder()
                    .event(event)
                    .seatNumber("A-" + i)
                    .price(new BigDecimal("1500.00"))
                    .status(TicketStatus.RESERVED)
                    .build());

            bookingRepository.save(Booking.builder()
                    .ticket(ticket)
                    .userId("user-" + i)
                    .status(BookingStatus.PENDING)
                    .createdAt(now.minusMinutes(10))
                    .expiresAt(now.minusMinutes(5))
                    .build());
        }

        // 3. Включаем и обнуляем статистику Hibernate строго перед запуском джобы
        SessionFactory sessionFactory = entityManagerFactory.unwrap(SessionFactory.class);
        Statistics statistics = sessionFactory.getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        // 4. Запускаем оптимизированную фоновую очистку
        bookingExpirationJob.cleanupExpiredBookings();

        // 5. Анализируем результаты (на английском, чтобы не было проблем с кодировкой консоли Windows)
        long totalQueries = statistics.getPrepareStatementCount();
        long entityLoads = statistics.getEntityLoadCount();

        System.out.println("=========================================");
        System.out.println("Expired bookings processed: " + expiredCount);
        System.out.println("Total SQL queries executed: " + totalQueries);
        System.out.println("Entities loaded in JVM:     " + entityLoads);
        System.out.println("=========================================");

        // Проверяем бизнес-логику: все брони EXPIRED, все билеты снова AVAILABLE, version увеличился на 1
        List<Booking> bookings = bookingRepository.findAll();
        assertThat(bookings).hasSize(expiredCount)
                .allMatch(b -> b.getStatus() == BookingStatus.EXPIRED);

        List<Ticket> tickets = ticketRepository.findAll();
        assertThat(tickets).hasSize(expiredCount)
                .allMatch(t -> t.getStatus() == TicketStatus.AVAILABLE && t.getVersion() == 1L);

        assertThat(totalQueries).isEqualTo(1L);
        assertThat(entityLoads).isZero();
    }
}
