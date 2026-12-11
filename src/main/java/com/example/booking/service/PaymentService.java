package com.example.booking.service;

import com.example.booking.controller.dto.BookingResponseDto;
import com.example.booking.entity.*;
import com.example.booking.entity.enums.*;
import com.example.booking.repository.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;

// Архитектурный разбор сервиса: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/payment-service.md
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final StringRedisTemplate redisTemplate;
    private final BookingRepository bookingRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public BookingResponseDto payBooking(Long bookingId, String idempotencyKey) {
        String redisKey = "idempotency:payment:" + idempotencyKey;

        // Разбор (атомарный SET NX и защита от LazyInitializationException): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/payment-service.md#шаг-1-атомарный-захват-ключа-в-redis-set-nx-ex-и-ветка-дубликатов
        Boolean isNewRequest = redisTemplate.opsForValue()
                .setIfAbsent(redisKey, "PROCESSING", Duration.ofHours(24));

        if (Boolean.FALSE.equals(isNewRequest)) {
            String currentState = redisTemplate.opsForValue().get(redisKey);
            if ("COMPLETED".equals(currentState)) {
                Booking existingBooking = bookingRepository.findByIdWithTicket(bookingId)
                        .orElseThrow(() -> new EntityNotFoundException("Booking not found"));
                return BookingResponseDto.from(existingBooking);
            }
            throw new IllegalStateException("Payment is already in progress");
        }

        try {
            // Разбор (FOR UPDATE vs SKIP LOCKED джобы и Dirty Checking): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/payment-service.md#шаг-2-транзакция-оплаты-for-update-и-стык-с-bookingexpirationjob
            Booking paidBooking = transactionTemplate.execute(status -> {
                Booking booking = bookingRepository.findByIdWithLock(bookingId)
                        .orElseThrow(() -> new EntityNotFoundException("Booking not found"));

                if (booking.getStatus() == BookingStatus.PAID) {
                    return booking;
                }
                if (booking.getStatus() != BookingStatus.PENDING ||
                        booking.getExpiresAt().isBefore(OffsetDateTime.now(clock))) {
                    throw new IllegalStateException("Booking is expired or invalid");
                }

                booking.setStatus(BookingStatus.PAID);
                Ticket ticket = booking.getTicket();
                ticket.setStatus(TicketStatus.SOLD);

                return booking;
            });

            // Разбор (фиксация COMPLETED и откат ключа в catch): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/service/payment-service.md#шаг-3-фиксация-результата-и-откат-ключа-при-ошибке
            redisTemplate.opsForValue().set(redisKey, "COMPLETED", Duration.ofHours(24));
            return BookingResponseDto.from(paidBooking);
        } catch (Exception ex) {
            redisTemplate.delete(redisKey);
            throw ex;
        }
    }
}