package com.tcleaner.dashboard.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import com.tcleaner.dashboard.DashboardHttpTest;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@DashboardHttpTest
class SystemHealthControllerTest {
    private static final String KEY = "worker:status:snapshot";
    @Autowired private StringRedisTemplate redis;
    @Autowired private SystemHealthController controller;

    @AfterEach
    void cleanup() {
        redis.delete(KEY);
    }

    private SystemHealthController.Health read(String data) {
        if (data == null) redis.delete(KEY);
        else redis.opsForValue().set(KEY, data);
        return controller.health();
    }

    private static String snapshot(long when, String primary, String fallback, int wait) {
        return """
                {"generatedAt":%d,"primary":"%s","fallback":"%s","primaryWait":%d,"fallbackWait":0,"maintenance":false}
                """.formatted(when, primary, fallback, wait);
    }

    static Stream<String> corruptSnapshots() {
        String valid = snapshot(Instant.now().getEpochSecond(), "active", "ready", 0);
        return Stream.of(
                valid.replace("\"primaryWait\":0,", ""),
                valid.replace("\"fallbackWait\":0,", ""),
                valid.replace(",\"maintenance\":false", ""),
                valid.replace("\"primaryWait\":0", "\"primaryWait\":null"),
                valid.replace("\"fallbackWait\":0", "\"fallbackWait\":null"),
                valid.replace("false", "null"),
                valid.replace("\"primaryWait\":0", "\"primaryWait\":\"0\""),
                valid.replace("\"fallbackWait\":0", "\"fallbackWait\":0.5"),
                valid.replace("false", "0"),
                valid + "{}",
                valid + "garbage");
    }

    @ParameterizedTest
    @MethodSource("corruptSnapshots")
    void corruptTelemetryCannotMasqueradeAsHealthyZeroValues(String invalid) {
        long now = Instant.now().getEpochSecond();
        assertThat(read(invalid)).isEqualTo(
                new SystemHealthController.Health(false, 0, "unknown", "unknown", 0, 0, false));
        assertThat(read(snapshot(now, "active", "ready", 0))).isEqualTo(
                new SystemHealthController.Health(true, now, "active", "ready", 0, 0, false));
    }

    @Test
    void preservesAccountStatesWithoutExposingAnySessionDetails() throws Exception {
        long now = Instant.now().getEpochSecond();
        var current = read(snapshot(now, "waiting", "active", 46));
        assertThat(current.available()).isTrue();
        assertThat(current.generatedAt()).isEqualTo(now);
        assertThat(current.primary()).isEqualTo("waiting");
        assertThat(current.primaryWait()).isEqualTo(46);
        assertThat(current.fallback()).isEqualTo("active");
        assertThat(current.maintenance()).isFalse();
        assertThat(new ObjectMapper().valueToTree(current).size()).isEqualTo(7);
        assertThat(read(snapshot(now, "active", "ready", 0)).fallback()).isEqualTo("ready");
        assertThat(read(snapshot(now, "active", "disabled", 0)).fallback()).isEqualTo("disabled");
        assertThat(read(snapshot(now, "active", "invalid", 0)).fallback()).isEqualTo("invalid");
        assertThat(read(snapshot(now, "invalid", "reconnecting", 0)).primary()).isEqualTo("invalid");
        assertThat(read(snapshot(now, "offline", "waiting", 0).replace("false", "true")).maintenance()).isTrue();
    }

    @Test
    void missingExpiredOrInvalidTelemetryNeverReportsAHealthyAccount() {
        long now = Instant.now().getEpochSecond();
        for (var invalid : new String[]{null, "not JSON", "null", "{}", "x".repeat(1025),
                "{\"generatedAt\":" + now + ",\"fallback\":\"ready\"}",
                "{\"generatedAt\":" + now + ",\"primary\":\"active\"}",
                snapshot(now - 40, "active", "ready", 0), snapshot(now + 180, "active", "ready", 0),
                snapshot(now, "not-an-account-state", "ready", 0), snapshot(now, "active", "private", 0),
                snapshot(now, "active", "ready", -1), snapshot(now, "active", "ready", 0).replace("fallbackWait\":0", "fallbackWait\":-1")}) {
            assertThat(read(invalid).available()).isFalse();
        }
    }

    @Test
    void redisUnavailableNeverReportsHealthy() throws Exception {
        // Reserve a loopback port without listening for Redis connections.
        try (var port = new Socket()) {
            port.bind(new InetSocketAddress("127.0.0.1", 0));
            var factory = new LettuceConnectionFactory("127.0.0.1", port.getLocalPort());
            factory.afterPropertiesSet();
            try {
                var isolated = new StringRedisTemplate(factory);
                assertThat(new SystemHealthController(isolated).health()).isEqualTo(
                        new SystemHealthController.Health(false, 0, "unknown", "unknown", 0, 0, false));
            } finally {
                factory.destroy();
            }
        }
    }
}
