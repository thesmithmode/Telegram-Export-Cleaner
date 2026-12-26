package com.tcleaner.dashboard.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SystemHealthControllerTest {
    private static final String KEY = "worker:status:snapshot";
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final SystemHealthController controller = new SystemHealthController(redis);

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
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn(invalid, snapshot(now, "active", "ready", 0));

        assertThat(controller.health()).isEqualTo(
                new SystemHealthController.Health(false, 0, "unknown", "unknown", 0, 0, false));
        assertThat(controller.health()).isEqualTo(
                new SystemHealthController.Health(true, now, "active", "ready", 0, 0, false));
    }

    @Test
    void preservesAccountStatesWithoutExposingAnySessionDetails() throws Exception {
        long now = Instant.now().getEpochSecond();
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn(snapshot(now, "waiting", "active", 46),
                snapshot(now, "active", "ready", 0), snapshot(now, "active", "disabled", 0),
                snapshot(now, "active", "invalid", 0), snapshot(now, "invalid", "reconnecting", 0),
                snapshot(now, "offline", "waiting", 0).replace("false", "true"));
        var current = controller.health();
        assertThat(current.available()).isTrue();
        assertThat(current.generatedAt()).isEqualTo(now);
        assertThat(current.primary()).isEqualTo("waiting");
        assertThat(current.primaryWait()).isEqualTo(46);
        assertThat(current.fallback()).isEqualTo("active");
        assertThat(current.maintenance()).isFalse();
        assertThat(new ObjectMapper().valueToTree(current).size()).isEqualTo(7);
        assertThat(controller.health().fallback()).isEqualTo("ready");
        assertThat(controller.health().fallback()).isEqualTo("disabled");
        assertThat(controller.health().fallback()).isEqualTo("invalid");
        assertThat(controller.health().primary()).isEqualTo("invalid");
        assertThat(controller.health().maintenance()).isTrue();
    }

    @Test
    void missingExpiredOrInvalidTelemetryNeverReportsAHealthyAccount() {
        long now = Instant.now().getEpochSecond();
        when(redis.opsForValue()).thenReturn(values);
        for (var invalid : new String[]{null, "not JSON", "null", "{}", "x".repeat(1025),
                "{\"generatedAt\":" + now + ",\"fallback\":\"ready\"}",
                "{\"generatedAt\":" + now + ",\"primary\":\"active\"}",
                snapshot(now - 40, "active", "ready", 0), snapshot(now + 180, "active", "ready", 0),
                snapshot(now, "not-an-account-state", "ready", 0), snapshot(now, "active", "private", 0),
                snapshot(now, "active", "ready", -1), snapshot(now, "active", "ready", 0).replace("fallbackWait\":0", "fallbackWait\":-1")}) {
            when(values.get(KEY)).thenReturn(invalid);
            assertThat(controller.health().available()).isFalse();
        }
        when(values.get(KEY)).thenThrow(new RedisConnectionFailureException("synthetic"));
        assertThat(controller.health().available()).isFalse();
    }
}
