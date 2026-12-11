package com.example.booking.repository;

import com.example.booking.entity.Booking;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Optional;

// Архитектурный разбор запросов и блокировок БД: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/booking-repository.md
public interface BookingRepository extends JpaRepository<Booking, Long> {

    // Разбор (PostgreSQL CTE + SKIP LOCKED, ручной version + 1 и флаги @Modifying): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/booking-repository.md#шаг-1-модифицирующий-postgresql-cte-без-проблемы-n1-releaseexpiredbookingsbatch
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            WITH expired_bookings AS (
                UPDATE bookings
                SET status = 'EXPIRED'
                WHERE id IN (
                    SELECT id
                    FROM bookings
                    WHERE status = 'PENDING'
                      AND expires_at < :now
                    ORDER BY expires_at ASC
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING ticket_id
            )
            UPDATE tickets
            SET status = 'AVAILABLE',
                version = version + 1
            WHERE id IN (SELECT ticket_id FROM expired_bookings)
                AND status = 'RESERVED'
            """, nativeQuery = true)
    int releaseExpiredBookingsBatch(@Param("now") OffsetDateTime now, @Param("limit") int limit);

    // Разбор (блокировка обеих таблиц через FOR UPDATE + JOIN FETCH на стыке с джобой): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/booking-repository.md#шаг-2-пессимистичная-блокировка-при-оплате-findbyidwithlock
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
    Optional<Booking> findByIdWithLock(@Param("id") Long id);

    // Разбор (чтение без блокировки и без LazyInitializationException для ретраев): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/booking-repository.md#шаг-3-лёгкое-чтение-без-блокировок-для-идемпотентных-ретраев-findbyidwithticket
    @Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
    Optional<Booking> findByIdWithTicket(@Param("id") Long id);
}