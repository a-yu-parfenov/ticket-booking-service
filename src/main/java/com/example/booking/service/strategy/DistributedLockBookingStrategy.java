package com.example.booking.service.strategy;

import com.example.booking.entity.*;
import com.example.booking.entity.enums.*;
import com.example.booking.repository.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.*;
import org.redisson.client.RedisException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service("distributedLockStrategy")
@RequiredArgsConstructor
public class DistributedLockBookingStrategy implements BookingStrategy {

    private final RedissonClient redissonClient;
    private final TransactionTemplate transactionTemplate;
    private final TicketRepository ticketRepository;
    private final BookingRepository bookingRepository;
    private final Clock clock;

    @Override
    public Booking book(Long ticketId, String userId) {
        String lockKey = "lock:ticket:" + ticketId;
        RLock lock = redissonClient.getLock(lockKey);

        log.debug("Attempting to acquire distributed lock. lockKey={}, ticketId={}, userId={}",
                lockKey, ticketId, userId);
        Instant waitStart = Instant.now();
        Instant lockAcquiredAt = null;

        try {
            boolean acquired = lock.tryLock(5, TimeUnit.SECONDS);

            long lockWaitMs = Duration.between(waitStart, Instant.now()).toMillis();

            if (!acquired) {
                log.warn("Failed to acquire distributed lock within timeout. lockKey={}, ticketId={}, userId={}, waitMs={}",
                        lockKey, ticketId, userId, lockWaitMs);
                throw new IllegalStateException("Could not acquire lock for ticket: " + ticketId);
            }

            lockAcquiredAt = Instant.now();
            if (lockWaitMs > 500) {
                log.warn("High distributed lock contention detected: long wait time. lockKey={}, ticketId={}, userId={}, lockWaitMs={}",
                        lockKey, ticketId, userId, lockWaitMs);
            } else {
                log.debug("Distributed lock acquired. lockKey={}, ticketId={}, userId={}, lockWaitMs={}",
                        lockKey, ticketId, userId, lockWaitMs);
            }

            Booking savedBooking = transactionTemplate.execute(status -> {
                Ticket ticket = ticketRepository.findById(ticketId)
                        .orElseThrow(() -> {
                            log.warn("Booking failed inside distributed lock: ticket not found. lockKey={}, ticketId={}, userId={}",
                                    lockKey, ticketId, userId);
                            return new EntityNotFoundException("Ticket not found: " + ticketId);
                        });

                if (ticket.getStatus() != TicketStatus.AVAILABLE) {
                    log.info("Booking rejected inside distributed lock: ticket already taken. lockKey={}, ticketId={}, userId={}, status={}",
                            lockKey, ticketId, userId, ticket.getStatus());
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

                return bookingRepository.save(booking);
            });

            long lockHoldMs = Duration.between(lockAcquiredAt, Instant.now()).toMillis();
            log.info("Ticket successfully reserved via distributed lock. bookingId={}, ticketId={}, userId={}, lockWaitMs={}, lockHoldMs={}",
                    savedBooking != null ? savedBooking.getId() : null, ticketId, userId, lockWaitMs, lockHoldMs);

            return savedBooking;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long waitMs = Duration.between(waitStart, Instant.now()).toMillis();
            log.error("Thread interrupted while waiting for distributed lock. lockKey={}, ticketId={}, userId={}, waitMs={}",
                    lockKey, ticketId, userId, waitMs, e);
            throw new IllegalStateException("Thread interrupted while acquiring lock", e);
        } catch (RedisException e) {
            long waitMs = Duration.between(waitStart, Instant.now()).toMillis();
            log.error("Redis infrastructure error during distributed locking. lockKey={}, ticketId={}, userId={}, waitMs={}",
                    lockKey, ticketId, userId, waitMs, e);
            throw e;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                try {
                    lock.unlock();
                    long totalHoldMs = (lockAcquiredAt != null)
                            ? Duration.between(lockAcquiredAt, Instant.now()).toMillis()
                            : -1;
                    log.debug("Distributed lock released. lockKey={}, ticketId={}, userId={}, holdMs={}",
                            lockKey, ticketId, userId, totalHoldMs);
                } catch (Exception e) {
                    log.error("Failed to release distributed lock cleanly. lockKey={}, ticketId={}, userId={}",
                            lockKey, ticketId, userId, e);
                }
            }
        }
    }
}