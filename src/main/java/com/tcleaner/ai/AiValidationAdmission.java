package com.tcleaner.ai;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** Shared admission for external key validation, model catalog, and probe calls. */
@Service
public class AiValidationAdmission {
    private static final String USER_PREFIX = "ai:validation:user:";
    private static final String GLOBAL_KEY = "ai:validation:inflight";
    private static final String PROVIDER_PREFIX = "ai:validation:provider:";
    private static final int GLOBAL_LIMIT = 8;
    private static final int PROVIDER_LIMIT = 4;
    private static final int LEASE_MILLIS = 120_000;
    // Leave room for Redis round trips, local processing and cleanup after the last HTTP request.
    private static final long OPENROUTER_CATALOG_LEASE_MILLIS =
            OpenRouterAdapter.VALIDATION_BUDGET.plusSeconds(15).toMillis();
    private static final int USER_STATE_TTL_SECONDS = 86_400;

    private static final RedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            local nowParts = redis.call('TIME')
            local now = tonumber(nowParts[1]) * 1000 + math.floor(tonumber(nowParts[2]) / 1000)
            local state = KEYS[1]
            local global = KEYS[2]
            local provider = KEYS[3]
            local lease = redis.call('HGET', state, 'lease')
            local leaseUntil = tonumber(redis.call('HGET', state, 'lease_until') or '0')
            if lease and leaseUntil > now then return 1 end
            if lease then
              redis.call('ZREM', global, lease)
              local oldProvider = redis.call('HGET', state, 'lease_provider')
              if oldProvider then redis.call('ZREM', 'ai:validation:provider:' .. oldProvider, lease) end
              redis.call('HDEL', state, 'lease', 'lease_until', 'lease_provider')
            end
            redis.call('ZREMRANGEBYSCORE', global, '-inf', now)
            redis.call('ZREMRANGEBYSCORE', provider, '-inf', now)
            local blockedUntil = tonumber(redis.call('HGET', state, 'blocked_until') or '0')
            if blockedUntil > now then return 4 end
            if redis.call('ZCARD', global) >= tonumber(ARGV[2])
              or redis.call('ZCARD', provider) >= tonumber(ARGV[3]) then return 3 end
            -- Catalog and model probe are sequential steps of one setup. A manual probe is still rate-limited independently.
            local startField = ARGV[7]
            local lastStart = tonumber(redis.call('HGET', state, startField) or '0')
            if now - lastStart < 5000 then
              local previousReject = tonumber(redis.call('HGET', state, 'last_reject') or '0')
              local rapid = tonumber(redis.call('HGET', state, 'rapid_rejections') or '0')
              if now - previousReject <= 10000 then rapid = rapid + 1 else rapid = 1 end
              redis.call('HSET', state, 'last_reject', now, 'rapid_rejections', rapid)
              if rapid >= 3 then
                local strikeAt = tonumber(redis.call('HGET', state, 'strike_at') or '0')
                local strikes = tonumber(redis.call('HGET', state, 'strikes') or '0')
                if now - strikeAt > 86400000 then strikes = 0 end
                strikes = strikes + 1
                local cooldown = 60000
                if strikes >= 2 then cooldown = 300000 end
                redis.call('HSET', state, 'strikes', strikes, 'strike_at', now,
                  'blocked_until', now + cooldown, 'rapid_rejections', 0)
              end
              redis.call('EXPIRE', state, tonumber(ARGV[5]))
              return 2
            end
            local expires = now + tonumber(ARGV[4])
            redis.call('ZADD', global, expires, ARGV[1])
            redis.call('ZADD', provider, expires, ARGV[1])
            redis.call('HSET', state, 'lease', ARGV[1], 'lease_until', expires,
              'lease_provider', ARGV[6], startField, now, 'rapid_rejections', 0, 'last_reject', 0)
            redis.call('EXPIRE', state, tonumber(ARGV[5]))
            redis.call('PEXPIRE', global, tonumber(ARGV[4]) + 60000)
            redis.call('PEXPIRE', provider, tonumber(ARGV[4]) + 60000)
            return 0
            """, Long.class);

    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'lease') == ARGV[1] then
              redis.call('HDEL', KEYS[1], 'lease', 'lease_until', 'lease_provider')
              redis.call('ZREM', KEYS[2], ARGV[1])
              redis.call('ZREM', KEYS[3], ARGV[1])
              return 1
            end
            return 0
            """, Long.class);

    public enum Status { ADMITTED, ALREADY_RUNNING, WAIT, SATURATED, COOLDOWN, UNAVAILABLE }

    public record Decision(Status status, Lease lease) {
        public boolean admitted() {
            return status == Status.ADMITTED;
        }
    }

    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }

    private final StringRedisTemplate redis;

    public AiValidationAdmission(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Decision acquire(long accountId, String providerId) {
        long leaseMillis = "openrouter".equals(providerId) ? OPENROUTER_CATALOG_LEASE_MILLIS : LEASE_MILLIS;
        return acquire(accountId, providerId, "last_start", leaseMillis);
    }

    public Decision acquireProbe(long accountId, String providerId) {
        return acquire(accountId, providerId, "last_probe_start", LEASE_MILLIS);
    }

    private Decision acquire(long accountId, String providerId, String startField, long leaseMillis) {
        if (accountId <= 0 || providerId == null || !providerId.matches("[a-z0-9_-]{1,40}")) {
            return new Decision(Status.UNAVAILABLE, null);
        }
        String leaseId = UUID.randomUUID().toString();
        String providerKey = PROVIDER_PREFIX + providerId;
        try {
            Long result = redis.execute(ACQUIRE,
                    List.of(USER_PREFIX + accountId, GLOBAL_KEY, providerKey),
                    leaseId, Integer.toString(GLOBAL_LIMIT), Integer.toString(PROVIDER_LIMIT),
                    Long.toString(leaseMillis), Integer.toString(USER_STATE_TTL_SECONDS), providerId, startField);
            Status status = scriptStatus(result);
            Lease lease = status == Status.ADMITTED ? () -> release(accountId, providerKey, leaseId) : null;
            return new Decision(status, lease);
        } catch (RuntimeException ex) {
            // Redis/provider infrastructure failures never become abuse strikes.
            return new Decision(Status.UNAVAILABLE, null);
        }
    }

    static Status scriptStatus(Long result) {
        if (result == null || result < 0 || result > 4) {
            return Status.UNAVAILABLE;
        }
        return switch (result.intValue()) {
            case 0 -> Status.ADMITTED;
            case 1 -> Status.ALREADY_RUNNING;
            case 2 -> Status.WAIT;
            case 3 -> Status.SATURATED;
            case 4 -> Status.COOLDOWN;
            default -> Status.UNAVAILABLE;
        };
    }

    private void release(long accountId, String providerKey, String leaseId) {
        try {
            redis.execute(RELEASE, List.of(USER_PREFIX + accountId, GLOBAL_KEY, providerKey), leaseId);
        } catch (RuntimeException ignored) {
            // The bounded lease expires automatically if Redis is unavailable here.
        }
    }
}
