package com.example.booking.job.service;

import com.example.booking.repository.BookingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

@Service
@RequiredArgsConstructor
public class BookingExpirationBatchService {

    private final BookingRepository bookingRepository;
    private final Clock clock;

    @Transactional(timeout = 5)
    public int releaseNextBatch(int batchSize) {
        return bookingRepository.releaseExpiredBookingsBatch(OffsetDateTime.now(clock), batchSize);
    }
}
