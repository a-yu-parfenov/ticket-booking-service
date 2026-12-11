package com.example.booking.service.strategy;

import com.example.booking.entity.*;
import com.example.booking.entity.enums.*;
import com.example.booking.repository.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

// Архитектурный разбор стратегии: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/strategy/pessimistic-strategy.md
@Slf4j
@Service("pessimisticStrategy")
@RequiredArgsConstructor
public class PessimisticBookingStrategy implements BookingStrategy {

    private final TicketRepository ticketRepository;
    private final BookingRepository bookingRepository;
    private final Clock clock;

    // Разбор (таймауты, FIFO-очередь и SQLState 55P03/40P01): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/strategy/pessimistic-strategy.md#шаг-1-два-уровня-таймаутов-transactionaltimeout--5-и-lock_timeout--3000
    @Override
    @Transactional(timeout = 5)
    public Booking book(Long ticketId, String userId) {
        log.debug("Attempting to acquire pessimistic lock for ticket. ticketId={}, userId={}", ticketId, userId);
        long lockStartNs = System.nanoTime();

        Ticket ticket;
        try {
            ticket = ticketRepository.findByIdWithPessimisticLock(ticketId)
                    .orElseThrow(() -> {
                        log.warn("Booking failed: ticket not found. ticketId={}, userId={}", ticketId, userId);
                        return new EntityNotFoundException("Ticket not found: " + ticketId);
                    });
        } catch (CannotAcquireLockException ex) {
            long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs);
            log.error("Failed to acquire pessimistic lock (timeout or deadlock). ticketId={}, userId={}, waitMs={}",
                    ticketId, userId, waitMs, ex);
            throw ex;
        } catch (PessimisticLockingFailureException ex) {
            long waitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs);
            log.error("Pessimistic locking failure. ticketId={}, userId={}, waitMs={}",
                    ticketId, userId, waitMs, ex);
            throw ex;
        }

        // Разбор (Dirty Checking, save() и диагностика lockWaitMs > 500 мс): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/strategy/pessimistic-strategy.md#шаг-3-изменение-состояния-сущности-dirty-checking-и-диагностика-долгих-ожиданий
        long lockWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockStartNs);
        if (lockWaitMs > 500) {
            log.warn("High pessimistic lock contention detected: long wait time. ticketId={}, userId={}, lockWaitMs={}",
                    ticketId, userId, lockWaitMs);
        } else {
            log.debug("Pessimistic lock acquired. ticketId={}, userId={}, lockWaitMs={}",
                    ticketId, userId, lockWaitMs);
        }

        if (ticket.getStatus() != TicketStatus.AVAILABLE) {
            log.info("Booking rejected after lock acquisition: ticket already taken. ticketId={}, userId={}, status={}, lockWaitMs={}",
                    ticketId, userId, ticket.getStatus(), lockWaitMs);
            throw new IllegalStateException("Ticket is not available");
        }

        ticket.setStatus(TicketStatus.RESERVED);
        ticketRepository.save(ticket);

        Booking booking = Booking.builder()
                .ticket(ticket)
                .userId(userId)
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
                .build();

        Booking savedBooking = bookingRepository.save(booking);

        log.info("Ticket successfully reserved via pessimistic lock. bookingId={}, ticketId={}, userId={}, lockWaitMs={}",
                savedBooking.getId(), ticketId, userId, lockWaitMs);

        return savedBooking;
    }
}