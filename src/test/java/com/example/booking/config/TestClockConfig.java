package com.example.booking.config;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.threeten.extra.MutableClock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;

@TestConfiguration
public class TestClockConfig {

    // Единая точка отсчёта времени для всех интеграционных тестов
    public static final Instant DEFAULT_TEST_INSTANT = Instant.parse("2026-01-01T12:00:00Z");

    @Bean
    @Primary
    public MutableClock mutableClock() {
        return MutableClock.of(DEFAULT_TEST_INSTANT, ZoneOffset.UTC);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logContextDiagnostics(ApplicationReadyEvent event) {
        ConfigurableApplicationContext context = event.getApplicationContext();

        // 1. Проверяем бины Clock и какой из них победил как @Primary
        Map<String, Clock> clocks = context.getBeansOfType(Clock.class);
        Clock activeClock = context.getBean(Clock.class);

        // 2. Считаем ваши проектные бины (фильтруем системные бины Spring)
        long appBeansCount = Arrays.stream(context.getBeanDefinitionNames())
                .filter(name -> {
                    Object bean = context.getBean(name);
                    return bean.getClass().getPackageName().startsWith("com.example.booking");
                })
                .count();

        System.out.println("\n================ SPRING TEST CONTEXT STATS ================");
        System.out.println("Активные профили:        " + Arrays.toString(context.getEnvironment().getActiveProfiles()));
        System.out.println("Всего бинов в контексте: " + context.getBeanDefinitionCount());
        System.out.println("Бинов проекта (booking): " + appBeansCount);
        System.out.println("Кандидаты Clock (" + clocks.size() + " шт.): " + clocks.keySet());
        System.out.println("Выбранный @Primary Clock: " + activeClock.getClass().getSimpleName() + " (" + activeClock.instant() + ")");
        System.out.println("===========================================================\n");
    }
}
