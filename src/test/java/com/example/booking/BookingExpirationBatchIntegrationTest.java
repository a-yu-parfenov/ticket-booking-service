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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Архитектурный разбор многобатчевого теста: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-expiration-batch-test.md
class BookingExpirationBatchIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private BookingExpirationJob bookingExpirationJob;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    // Разбор (математика 3 батчей 100+100+50 и аудит через Hibernate Statistics): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-expiration-batch-test.md#шаг-2-программный-аудит-sql-запросов-через-hibernate-statistics
    @Test
    @DisplayName("Многобатчевая очистка: 250 просроченных броней обрабатываются за 3 батча (100 + 100 + 50)")
    void shouldProcessAllExpiredBookingsAcrossMultipleBatches() {
        int expiredCount = 250;
        int activeCount = 5;
        OffsetDateTime now = OffsetDateTime.now(clock);

        // Разбор (оптимизация подготовки через saveAll и нюанс GenerationType.IDENTITY): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-expiration-batch-test.md#шаг-1-оптимизация-подготовки-тестовых-данных-saveall-и-нюанс-identity
        Event event = eventRepository.save(Event.builder()
                .name("Mega Stadium Show")
                .eventDate(now.plusDays(30))
                .build());

        List<Ticket> tickets = new ArrayList<>(expiredCount + activeCount);
        for (int i = 1; i <= expiredCount + activeCount; i++) {
            tickets.add(Ticket.builder()
                    .event(event)
                    .seatNumber("SECTOR-A-" + i)
                    .price(new BigDecimal("3000.00"))
                    .status(TicketStatus.RESERVED)
                    .build());
        }
        tickets = ticketRepository.saveAll(tickets);

        List<Booking> bookings = new ArrayList<>(expiredCount + activeCount);
        for (int i = 0; i < expiredCount; i++) {
            bookings.add(Booking.builder()
                    .ticket(tickets.get(i))
                    .userId("expired-user-" + i)
                    .status(BookingStatus.PENDING)
                    .createdAt(now.minusMinutes(15))
                    .expiresAt(now.minusMinutes(5))
                    .build());
        }
        for (int i = expiredCount; i < expiredCount + activeCount; i++) {
            bookings.add(Booking.builder()
                    .ticket(tickets.get(i))
                    .userId("active-user-" + i)
                    .status(BookingStatus.PENDING)
                    .createdAt(now)
                    .expiresAt(now.plusMinutes(10))
                    .build());
        }
        bookingRepository.saveAll(bookings);

        // 2. Включаем и сбрасываем счётчики Hibernate строго перед запуском джобы
        SessionFactory sessionFactory = entityManagerFactory.unwrap(SessionFactory.class);
        Statistics statistics = sessionFactory.getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        // 3. Запускаем фоновую очистку
        bookingExpirationJob.cleanupExpiredBookings();

        long totalQueries = statistics.getPrepareStatementCount();
        long entityLoads = statistics.getEntityLoadCount();

        System.out.println("=========================================");
        System.out.println("Expired bookings cleaned:   " + expiredCount);
        System.out.println("Total SQL queries executed: " + totalQueries);
        System.out.println("Entities loaded in JVM:     " + entityLoads);
        System.out.println("=========================================");

        // 4. Проверяем количество запросов: ровно 3 батча (100 + 100 + 50)
        assertThat(totalQueries).isEqualTo(3L);
        assertThat(entityLoads).isZero();

        // 5. Проверяем итоговое состояние в БД: 250 EXPIRED/AVAILABLE и 5 PENDING/RESERVED
        List<Booking> allBookings = bookingRepository.findAll();
        assertThat(allBookings.stream().filter(b -> b.getStatus() == BookingStatus.EXPIRED).count())
                .isEqualTo(expiredCount);
        assertThat(allBookings.stream().filter(b -> b.getStatus() == BookingStatus.PENDING).count())
                .isEqualTo(activeCount);

        List<Ticket> allTickets = ticketRepository.findAll();
        assertThat(allTickets.stream().filter(t -> t.getStatus() == TicketStatus.AVAILABLE && t.getVersion() == 1L).count())
                .isEqualTo(expiredCount);
        assertThat(allTickets.stream().filter(t -> t.getStatus() == TicketStatus.RESERVED && t.getVersion() == 0L).count())
                .isEqualTo(activeCount);
    }
}
