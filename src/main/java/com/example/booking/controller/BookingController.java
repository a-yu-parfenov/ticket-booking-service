package com.example.booking.controller;

import com.example.booking.controller.dto.*;
import com.example.booking.entity.Booking;
import com.example.booking.repository.TicketRepository;
import com.example.booking.service.PaymentService;
import com.example.booking.service.strategy.BookingStrategy;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

// Архитектурный разбор контроллера: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/controller/booking-controller.md
@RestController
@RequestMapping("/api/v1/bookings")
@RequiredArgsConstructor
public class BookingController {

    // Разбор (паттерн Strategy через Spring DI Map<String, BookingStrategy>): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/controller/booking-controller.md#шаг-1-динамический-выбор-алгоритма-паттерн-strategy-через-mapstring-bookingstrategy
    private final Map<String, BookingStrategy> strategies;

    private final PaymentService paymentService;

    private final TicketRepository ticketRepository;

    public record TicketViewDto(Long id, String eventName, String seatNumber, java.math.BigDecimal price, String status) {}

    // Разбор (чтение без LazyInitializationException и N+1 при open-in-view=false): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/controller/booking-controller.md#шаг-2-чтение-списка-билетов-без-lazyinitializationexception-и-n1-getalltickets
    @GetMapping("/tickets")
    public List<TicketViewDto> getAllTickets() {
        return ticketRepository.findAllWithEventOrderByIdAsc().stream()
                .map(t -> new TicketViewDto(
                        t.getId(),
                        t.getEvent().getName(),
                        t.getSeatNumber(),
                        t.getPrice(),
                        t.getStatus().name()
                ))
                .toList();
    }

    // Разбор (REST-статусы 201 vs 200 и передача Idempotency-Key в заголовке): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/controller/booking-controller.md#шаг-3-rest-семантика-и-идемпотентность-через-http-заголовок-idempotency-key
    @PostMapping
    public ResponseEntity<BookingResponseDto> createBooking(@RequestBody BookingRequestDto request) {
        String strategyKey = request.strategy() != null ? request.strategy() : "pessimisticStrategy";
        BookingStrategy strategy = strategies.get(strategyKey);
        if (strategy == null) {
            throw new IllegalArgumentException("Unknown booking strategy: " + strategyKey);
        }

        Booking booking = strategy.book(request.ticketId(), request.userId());
        return ResponseEntity.status(HttpStatus.CREATED).body(BookingResponseDto.from(booking));
    }

    @PostMapping("/{id}/pay")
    public ResponseEntity<BookingResponseDto> payBooking(
            @PathVariable Long id,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return ResponseEntity.ok(paymentService.payBooking(id, idempotencyKey));
    }
}