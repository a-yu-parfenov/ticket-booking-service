package com.example.booking;

import com.example.booking.config.TestClockConfig;
import com.example.booking.repository.BookingRepository;
import com.example.booking.repository.EventRepository;
import com.example.booking.repository.TicketRepository;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.threeten.extra.MutableClock;

@SpringBootTest
@Import(TestClockConfig.class)
public abstract class AbstractIntegrationTest {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @Autowired
    protected EventRepository eventRepository;

    @Autowired
    protected TicketRepository ticketRepository;

    @Autowired
    protected BookingRepository bookingRepository;

    @Autowired
    protected StringRedisTemplate redisTemplate;

    @Autowired
    protected MutableClock clock;

    @BeforeEach
    void resetClock() {
        clock.setInstant(TestClockConfig.DEFAULT_TEST_INSTANT);
    }

    @BeforeEach
    void cleanUpInfrastructure() {
        bookingRepository.deleteAllInBatch();
        ticketRepository.deleteAllInBatch();
        eventRepository.deleteAllInBatch();

        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
    }
}
