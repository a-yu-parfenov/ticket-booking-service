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
import java.time.*;

@Service
@RequiredArgsConstructor
public class PaymentService {

    private final StringRedisTemplate redisTemplate;
    private final BookingRepository bookingRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public BookingResponseDto payBooking(Long bookingId, String idempotencyKey) {
        String redisKey = "idempotency:payment:" + idempotencyKey;

        Boolean isNewRequest = redisTemplate.opsForValue()
                .setIfAbsent(redisKey, "PROCESSING", Duration.ofHours(24));

        if (Boolean.FALSE.equals(isNewRequest)) {
            String currentState = redisTemplate.opsForValue().get(redisKey);
            if ("PROCESSING".equals(currentState)) {
                throw new IllegalStateException("Payment is already in progress");
            }
            Booking existingBooking = bookingRepository.findByIdWithTicket(bookingId)
                    .orElseThrow(() -> new EntityNotFoundException("Booking not found"));
            return BookingResponseDto.from(existingBooking);
        }

        try {
            Booking paidBooking = transactionTemplate.execute(status -> {
                Booking booking = bookingRepository.findByIdWithLock(bookingId)
                        .orElseThrow(() -> new EntityNotFoundException("Booking not found"));

                if (booking.getStatus() == BookingStatus.PAID) {
                    return booking;
                }
                if (booking.getStatus() != BookingStatus.PENDING
                        || booking.getExpiresAt().isBefore(OffsetDateTime.now(clock))) {
                    throw new IllegalStateException("Booking is expired or invalid");
                }

                booking.setStatus(BookingStatus.PAID);
                Ticket ticket = booking.getTicket();
                ticket.setStatus(TicketStatus.SOLD);

                return booking;
            });

            redisTemplate.opsForValue().set(redisKey, "COMPLETED", Duration.ofHours(24));
            return BookingResponseDto.from(paidBooking);
        } catch (Exception ex) {
            redisTemplate.delete(redisKey);
            throw ex;
        }
    }
}