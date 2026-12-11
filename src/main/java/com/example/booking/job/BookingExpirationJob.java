package com.example.booking.job;

import com.example.booking.job.service.BookingExpirationBatchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

// Архитектурный разбор (эволюция от N+1 к кластерному CTE-батчингу): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/job/booking-expiration-job.md#1-архитектурный-обзор-эволюция-от-orm-цикла-с-n1-к-кластерному-cte-батчингу
@Component
@RequiredArgsConstructor
@Slf4j
public class BookingExpirationJob {

    private final BookingExpirationBatchService expirationBatchService;

    private static final int BATCH_SIZE = 100;
    private static final int MAX_BATCHES_PER_RUN = 20;
    private static final long TIME_BUDGET_SECONDS = 10L;

    // Разбор (SKIP LOCKED, partial index и fixedDelay vs fixedRate): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/job/booking-expiration-job.md#шаг-1-кластерная-координация-без-shedlock-и-частичный-индекс-postgresql
    @Scheduled(fixedDelay = 60_000)
    public void cleanupExpiredBookings() {
        int totalReleased = 0;
        int batchCount = 0;
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIME_BUDGET_SECONDS);

        try {
            // Разбор (цикл do-while, MAX_BATCHES_PER_RUN и TIME_BUDGET_SECONDS): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/job/booking-expiration-job.md#шаг-2-цикл-do-while-и-двойной-предохранитель-max_batches--time_budget
            int batchReleased;
            do {
                batchReleased = expirationBatchService.releaseNextBatch(BATCH_SIZE);
                totalReleased += batchReleased;
                batchCount++;

                if (batchCount >= MAX_BATCHES_PER_RUN || System.nanoTime() > deadlineNanos) {
                    log.warn("Cleanup batch limit or time budget reached. totalReleased={}, batches={}",
                            totalReleased, batchCount);
                    break;
                }
            } while (batchReleased == BATCH_SIZE);

            if (totalReleased > 0) {
                log.info("Cleanup finished. Total expired bookings released: {}, batches: {}",
                        totalReleased, batchCount);
            }
        } catch (Exception ex) {
            log.error("Failed during expired bookings cleanup. totalReleasedBeforeError={}, batches={}",
                    totalReleased, batchCount, ex);
        }
    }
}