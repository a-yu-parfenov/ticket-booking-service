package com.example.booking.controller.dto;

import com.example.booking.entity.Booking;
import java.time.OffsetDateTime;

public record BookingResponseDto(Long id, Long ticketId, String status, OffsetDateTime expiresAt) {
    public static BookingResponseDto from(Booking booking) {
        return new BookingResponseDto(
                booking.getId(),
                booking.getTicket().getId(),
                booking.getStatus().name(),
                booking.getExpiresAt()
        );
    }
}