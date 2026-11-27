package com.example.booking.repository;

import com.example.booking.entity.Ticket;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TicketRepository extends JpaRepository<Ticket, Long> {

    @Query("SELECT t FROM Ticket t JOIN FETCH t.event ORDER BY t.id ASC")
    List<Ticket> findAllWithEventOrderByIdAsc();

    List<Ticket> findAllByOrderByIdAsc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)

    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000")})
    @Query("SELECT t FROM Ticket t WHERE t.id = :id")
    Optional<Ticket> findByIdWithPessimisticLock(@Param("id") Long id);
}