package com.tcleaner.dashboard.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Set;

/** Owner-only telemetry. Never expose raw Redis payloads or use an old account mode as a heartbeat. */
@RestController
public class SystemHealthController {
    private static final String SNAPSHOT = "worker:status:snapshot";
    private static final Set<String> PRIMARY = Set.of("active", "waiting", "invalid", "offline");
    private static final Set<String> FALLBACK = Set.of("active", "ready", "waiting", "invalid", "disabled", "reconnecting");
    private static final ObjectReader SNAPSHOT_READER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build().readerFor(Snapshot.class);

    private final StringRedisTemplate redis;

    public SystemHealthController(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public record Health(boolean available, long generatedAt, String primary, String fallback,
                         long primaryWait, long fallbackWait, boolean maintenance) {
        private static final Health UNKNOWN = new Health(false, 0, "unknown", "unknown", 0, 0, false);
    }

    private record Snapshot(long generatedAt, String primary, String fallback,
                            long primaryWait, long fallbackWait, boolean maintenance) { }

    @GetMapping("/dashboard/api/admin/system-health")
    public Health health() {
        try {
            String raw = redis.opsForValue().get(SNAPSHOT);
            if (raw == null || raw.length() > 1024) return Health.UNKNOWN;
            Snapshot status = SNAPSHOT_READER.readValue(raw);
            long now = Instant.now().getEpochSecond();
            if (status == null || status.generatedAt() < now - 35 || status.generatedAt() > now + 5
                    || status.primary() == null || !PRIMARY.contains(status.primary())
                    || status.fallback() == null || !FALLBACK.contains(status.fallback())
                    || status.primaryWait() < 0 || status.fallbackWait() < 0) {
                return Health.UNKNOWN;
            }
            return new Health(true, status.generatedAt(), status.primary(), status.fallback(),
                    status.primaryWait(), status.fallbackWait(), status.maintenance());
        } catch (DataAccessException | JsonProcessingException ex) {
            return Health.UNKNOWN;
        }
    }
}
