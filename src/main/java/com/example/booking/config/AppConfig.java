package com.example.booking.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Clock;

// Архитектурный разбор конфигурации: https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/config/app-config.md
// Разбор (почему @EnableRetry должен оборачивать @Transactional снаружи): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/config/app-config.md#шаг-1-приоритет-aop-прокси-enableretryorder--orderedlowest_precedence---1
@Configuration
@EnableRetry(order = Ordered.LOWEST_PRECEDENCE - 1)
@EnableScheduling
public class AppConfig {

    // Разбор (системный вызов vDSO в Linux и тестируемость времени): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/config/app-config.md#шаг-2-единый-источник-времени-в-utc-clocksystemutc
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    // Разбор (устройство DelayedWorkQueue, кластер и Java 21 Virtual Threads): https://github.com/a-yu-parfenov/ticket-booking-service/blob/main/docs/code-walkthrough/config/app-config.md#шаг-3-изолированный-пул-потоков-планировщика-threadpooltaskscheduler
    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("booking-scheduler-");
        scheduler.initialize();
        return scheduler;
    }
}
