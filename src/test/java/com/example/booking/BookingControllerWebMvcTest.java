package com.example.booking;

import com.example.booking.controller.BookingController;
import com.example.booking.controller.dto.BookingRequestDto;
import com.example.booking.controller.dto.BookingResponseDto;
import com.example.booking.entity.Booking;
import com.example.booking.entity.Event;
import com.example.booking.entity.Ticket;
import com.example.booking.entity.enums.BookingStatus;
import com.example.booking.entity.enums.TicketStatus;
import com.example.booking.repository.TicketRepository;
import com.example.booking.service.PaymentService;
import com.example.booking.service.strategy.BookingStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Архитектурный разбор тестирования веб-слоя: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-controller-webmvc-test.md
// Разбор (@WebMvcTest, Web Slice и сборка Map из @MockBean): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-controller-webmvc-test.md#шаг-1-срез-веб-слоя-webmvctest-и-сборка-map-из-именованных-mockbean
@WebMvcTest(BookingController.class)
class BookingControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean(name = "pessimisticStrategy")
    private BookingStrategy pessimisticStrategy;

    @MockBean(name = "optimisticStrategy")
    private BookingStrategy optimisticStrategy;

    @MockBean(name = "distributedLockStrategy")
    private BookingStrategy distributedLockStrategy;

    @MockBean
    private PaymentService paymentService;

    @MockBean
    private TicketRepository ticketRepository;

    @Test
    @DisplayName("GET /api/v1/bookings/tickets -> возвращает список доступных мест в формате TicketViewDto")
    void shouldReturnAllTickets() throws Exception {
        Event event = Event.builder()
                .id(1L)
                .name("Highload Conf")
                .eventDate(OffsetDateTime.now().plusDays(5))
                .build();

        Ticket ticket = Ticket.builder()
                .id(10L)
                .event(event)
                .seatNumber("VIP-1")
                .price(new BigDecimal("5000.00"))
                .status(TicketStatus.AVAILABLE)
                .build();

        when(ticketRepository.findAllWithEventOrderByIdAsc()).thenReturn(List.of(ticket));

        mockMvc.perform(get("/api/v1/bookings/tickets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size()").value(1))
                .andExpect(jsonPath("$[0].id").value(10))
                .andExpect(jsonPath("$[0].eventName").value("Highload Conf"))
                .andExpect(jsonPath("$[0].seatNumber").value("VIP-1"))
                .andExpect(jsonPath("$[0].price").value(5000.00))
                .andExpect(jsonPath("$[0].status").value("AVAILABLE"));
    }

    // Разбор (проверка HTTP-цикла через MockMvc, jsonPath и verifyNoInteractions): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/test/booking-controller-webmvc-test.md#шаг-2-проверка-http-запросов-jsonpath-и-изоляции-вызовов-mockmvc
    @Test
    @DisplayName("POST /api/v1/bookings -> использует указанную стратегию и возвращает 201 Created")
    void shouldCreateBookingWithSpecifiedStrategy() throws Exception {
        Ticket ticket = Ticket.builder().id(10L).build();
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(5);
        Booking savedBooking = Booking.builder()
                .id(100L)
                .ticket(ticket)
                .userId("user-1")
                .status(BookingStatus.PENDING)
                .expiresAt(expiresAt)
                .build();

        when(optimisticStrategy.book(10L, "user-1")).thenReturn(savedBooking);

        BookingRequestDto request = new BookingRequestDto(10L, "user-1", "optimisticStrategy");

        mockMvc.perform(post("/api/v1/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(100))
                .andExpect(jsonPath("$.ticketId").value(10))
                .andExpect(jsonPath("$.status").value("PENDING"));

        verify(optimisticStrategy).book(10L, "user-1");
        verifyNoInteractions(pessimisticStrategy, distributedLockStrategy);
    }

    @Test
    @DisplayName("POST /api/v1/bookings -> если strategy == null, по умолчанию выбирается pessimisticStrategy")
    void shouldFallbackToPessimisticStrategyWhenStrategyIsNull() throws Exception {
        Ticket ticket = Ticket.builder().id(10L).build();
        Booking savedBooking = Booking.builder()
                .id(101L)
                .ticket(ticket)
                .userId("user-2")
                .status(BookingStatus.PENDING)
                .expiresAt(OffsetDateTime.now().plusMinutes(5))
                .build();

        when(pessimisticStrategy.book(10L, "user-2")).thenReturn(savedBooking);

        BookingRequestDto request = new BookingRequestDto(10L, "user-2", null);

        mockMvc.perform(post("/api/v1/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(101));

        verify(pessimisticStrategy).book(10L, "user-2");
    }

    @Test
    @DisplayName("POST /api/v1/bookings/{id}/pay -> передаёт Idempotency-Key в PaymentService и возвращает 200 OK")
    void shouldPayBookingWhenIdempotencyKeyHeaderIsPresent() throws Exception {
        String idempotencyKey = "idem-key-123";
        BookingResponseDto responseDto = new BookingResponseDto(
                100L, 10L, "PAID", OffsetDateTime.now().plusMinutes(5)
        );

        when(paymentService.payBooking(100L, idempotencyKey)).thenReturn(responseDto);

        mockMvc.perform(post("/api/v1/bookings/{id}/pay", 100L)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(100))
                .andExpect(jsonPath("$.ticketId").value(10))
                .andExpect(jsonPath("$.status").value("PAID"));

        verify(paymentService).payBooking(100L, idempotencyKey);
    }

    @Test
    @DisplayName("POST /api/v1/bookings/{id}/pay -> возвращает 400 Bad Request, если отсутствует заголовок Idempotency-Key")
    void shouldReturnBadRequestWhenIdempotencyKeyHeaderIsMissing() throws Exception {
        mockMvc.perform(post("/api/v1/bookings/{id}/pay", 100L))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(paymentService);
    }
}
