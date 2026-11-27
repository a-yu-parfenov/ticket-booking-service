package com.example.booking.service.strategy;

import com.example.booking.entity.Booking;

public interface BookingStrategy {
    Booking book(Long ticketId, String userId);
}