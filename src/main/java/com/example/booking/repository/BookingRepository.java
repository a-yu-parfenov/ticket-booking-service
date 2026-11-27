package com.example.booking.repository;

import com.example.booking.entity.Booking;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, Long> {

    @Query(value = """
        SELECT * FROM bookings
        WHERE status = 'PENDING' AND expires_at < :now
        LIMIT :limit
        FOR UPDATE SKIP LOCKED
        """, nativeQuery = true)
    List<Booking> findExpiredBookingsForUpdate(@Param("now") OffsetDateTime now, @Param("limit") int limit);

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

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
    Optional<Booking> findByIdWithLock(@Param("id") Long id);

    @Query("SELECT b FROM Booking b JOIN FETCH b.ticket WHERE b.id = :id")
    Optional<Booking> findByIdWithTicket(@Param("id") Long id);
}