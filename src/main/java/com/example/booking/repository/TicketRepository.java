package com.example.booking.repository;

import com.example.booking.entity.Ticket;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

// Архитектурный разбор (JPA, PostgreSQL MVCC и пул HikariCP): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/ticket-repository.md
public interface TicketRepository extends JpaRepository<Ticket, Long> {

    // Разбор (отключённый OSIV, LazyInitializationException, N+1 и JOIN FETCH): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/ticket-repository.md#шаг-1-чтение-списка-билетов-с-join-fetch-при-отключённом-osiv-findallwitheventorderByidasc
    @Query("SELECT t FROM Ticket t JOIN FETCH t.event ORDER BY t.id ASC")
    List<Ticket> findAllWithEventOrderByIdAsc();

    // Разбор (LockModeType, SET LOCAL lock_timeout, MVCC и HikariCP): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/repository/ticket-repository.md#шаг-2-эксклюзивная-блокировка-строки-findbyidwithpessimisticlock-и-режимы-lockmodetype
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000")})
    @Query("SELECT t FROM Ticket t WHERE t.id = :id")
    Optional<Ticket> findByIdWithPessimisticLock(@Param("id") Long id);
}