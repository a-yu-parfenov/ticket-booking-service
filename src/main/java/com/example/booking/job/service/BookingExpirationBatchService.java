package com.example.booking.job.service;

import com.example.booking.repository.BookingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

// Архитектурный разбор (Spring AOP Self-Invocation и батчинг): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/job/booking-expiration-batch-service.md#1-архитектурный-обзор-матрёшка-вызова-между-bookingexpirationjob-и-bookingexpirationbatchservice
@Service
@RequiredArgsConstructor
public class BookingExpirationBatchService {

    private final BookingRepository bookingRepository;
    private final Clock clock;

    /**
     * Выполняет очистку одного батча в отдельной короткой транзакции.
     * Вынесен в отдельный бин, чтобы при вызове из цикла в BookingExpirationJob
     * корректно срабатывал Spring AOP прокси (@Transactional) на каждую итерацию.
     */
    // Разбор (почему используем Clock вместо OffsetDateTime.now()): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/job/booking-expiration-batch-service.md#шаг-1-короткая-транзакция-и-детерминированное-время-clock
    @Transactional(timeout = 5)
    public int releaseNextBatch(int batchSize) {
        return bookingRepository.releaseExpiredBookingsBatch(OffsetDateTime.now(clock), batchSize);
    }
}
