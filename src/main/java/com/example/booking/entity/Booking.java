package com.example.booking.entity;

import com.example.booking.entity.enums.BookingStatus;
import jakarta.persistence.*;
import lombok.*;
import java.time.OffsetDateTime;

@Entity
@Table(name = "bookings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class Booking {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ticket_id", nullable = false)
    private Ticket ticket;

    private String userId;

    @Enumerated(EnumType.STRING)
    private BookingStatus status;

    private OffsetDateTime expiresAt;
    private OffsetDateTime createdAt;
}