package com.example.booking.service.strategy;

import com.example.booking.entity.*;
import com.example.booking.entity.enums.*;
import com.example.booking.repository.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.retry.RetryContext;
import org.springframework.retry.annotation.*;
import org.springframework.retry.support.RetrySynchronizationManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

@Slf4j
@Service("optimisticStrategy")
@RequiredArgsConstructor
public class OptimisticBookingStrategy implements BookingStrategy {

    private final TicketRepository ticketRepository;
    private final BookingRepository bookingRepository;
    private final Clock clock;

    @Override
    @Retryable(
            retryFor = ObjectOptimisticLockingFailureException.class,
            maxAttempts = 4,
            backoff = @Backoff(delay = 30, multiplier = 2, random = true)
    )
    @Transactional
    public Booking book(Long ticketId, String userId) {
        // Узнаём номер текущей попытки из контекста Spring Retry (0 = первая, 1+ = ретрай)
        RetryContext retryContext = RetrySynchronizationManager.getContext();
        int attempt = (retryContext != null) ? retryContext.getRetryCount() + 1 : 1;

        if (attempt > 1) {
            log.warn("Optimistic lock conflict: retrying booking. ticketId={}, userId={}, attempt={}",
                    ticketId, userId, attempt);
        }

        Ticket ticket = ticketRepository.findById(ticketId)
                .orElseThrow(() -> {
                    log.warn("Booking failed: ticket not found. ticketId={}, userId={}", ticketId, userId);
                    return new EntityNotFoundException("Ticket not found: " + ticketId);
                });

        if (ticket.getStatus() != TicketStatus.AVAILABLE) {
            log.info("Booking rejected: ticket is not available. ticketId={}, userId={}, status={}, version={}",
                    ticketId, userId, ticket.getStatus(), ticket.getVersion());
            throw new IllegalStateException("Ticket is not available");
        }

        ticket.setStatus(TicketStatus.RESERVED);
        ticketRepository.saveAndFlush(ticket);

        Booking booking = Booking.builder()
                .ticket(ticket)
                .userId(userId)
                .status(BookingStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .expiresAt(OffsetDateTime.now(clock).plusMinutes(5))
                .build();

        Booking savedBooking = bookingRepository.save(booking);

        log.info("Ticket successfully reserved. bookingId={}, ticketId={}, userId={}, newVersion={}, attempt={}",
                savedBooking.getId(), ticketId, userId, ticket.getVersion(), attempt);

        return savedBooking;
    }

    @Recover
    public Booking recoverFromOptimisticLock(ObjectOptimisticLockingFailureException ex, Long ticketId, String userId) {
        log.error("Booking failed after max retry attempts due to high contention. ticketId={}, userId={}",
                ticketId, userId, ex);
        throw ex;
    }
}