package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BotRateAdmissionTest {
    @Test
    void backgroundAdmissionRequiresAnExplicitAvailableSlot() {
        assertThat(BotRateAdmission.backgroundAllowed(null)).isFalse();
        assertThat(BotRateAdmission.backgroundAllowed(200L)).isFalse();
        assertThat(BotRateAdmission.backgroundAllowed(0L)).isTrue();
        assertThat(BotRateAdmission.backgroundAllowed(-1L)).isTrue();
    }
    @Test
    void unknownDelayAdmitsAndExcessiveDelayFailsImmediately() throws TelegramApiException {
        assertThat(BotRateAdmission.delay(null, Duration.ofSeconds(8).toNanos())).isNull();
        assertThat(BotRateAdmission.delay(0L, Duration.ofSeconds(8).toNanos())).isNull();
        assertThrows(TelegramApiException.class,
                () -> BotRateAdmission.delay(10_000L, Duration.ofSeconds(8).toNanos()));
    }

    @Test
    void realRedisConnectionFailureAllowsAdmission() throws Exception {
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var config = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build();
            var factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration("127.0.0.1", reserved.getLocalPort()), config);
            factory.afterPropertiesSet();
            try {
                var template = new StringRedisTemplate(factory);
                template.afterPropertiesSet();
                var messenger = new BotMessenger(new OkHttpTelegramClient("synthetic"), "synthetic", template);
                assertDoesNotThrow(() -> messenger.awaitBotApiSlot(null));
            } finally {
                factory.destroy();
            }
        }
    }

    @Test
    void backgroundEditIsDroppedWhenRedisConnectionFails() throws Exception {
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var config = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build();
            var factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration("127.0.0.1", reserved.getLocalPort()), config);
            factory.afterPropertiesSet();
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
                @Override public void callStart(okhttp3.Call call) { calls.incrementAndGet(); }
            }).build();
            try {
                var template = new StringRedisTemplate(factory);
                template.afterPropertiesSet();
                var client = new OkHttpTelegramClient(http, "synthetic",
                        new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
                new BotMessenger(client, "synthetic", template).editQueuePosition(42, 3, "outage", null);
                assertThat(calls).hasValue(0);
            } finally {
                factory.destroy();
                http.dispatcher().executorService().shutdown();
                http.connectionPool().evictAll();
            }
        }
    }

    @Test
    void interruptedAdmissionPreservesInterruptAndStopsBeforeSending() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(TelegramApiException.class, () -> BotRateAdmission.pause(Duration.ofMillis(1)));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
