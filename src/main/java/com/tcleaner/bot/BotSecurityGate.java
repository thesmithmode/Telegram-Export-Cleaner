package com.tcleaner.bot;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class BotSecurityGate {

    private static final Logger log = LoggerFactory.getLogger(BotSecurityGate.class);

    private static final String BLOCKED_KEY_PREFIX = "bot:blocked:";
    private static final int FLOOD_CAPACITY = 8;
    private static final long NANOS_PER_TOKEN = Duration.ofSeconds(1).toNanos();
    private static final Duration FLOOD_WINDOW = Duration.ofSeconds(5);

    private final StringRedisTemplate redis;
    private final java.util.function.LongSupplier nanoTime;
    private io.micrometer.core.instrument.Counter blacklistFailures;

    private static final class FloodBucket {
        private long updatedAt;
        private long credit = FLOOD_CAPACITY * NANOS_PER_TOKEN;

        private FloodBucket(long now) {
            updatedAt = now;
        }

        synchronized boolean isFlooded(long now) {
            long elapsed = Math.max(0, now - updatedAt);
            if (elapsed > 0) {
                credit += Math.min(elapsed, FLOOD_CAPACITY * NANOS_PER_TOKEN - credit);
                updatedAt = now;
            }
            if (credit < NANOS_PER_TOKEN) {
                return true;
            }
            credit -= NANOS_PER_TOKEN;
            return false;
        }
    }

    private final Cache<Long, FloodBucket> floodCounters = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofSeconds(FLOOD_CAPACITY))
            .maximumSize(20_000)
            .build();

    private final Cache<Long, AtomicInteger> aiFloodCounters = Caffeine.newBuilder()
            .expireAfterWrite(FLOOD_WINDOW)
            .maximumSize(20_000)
            .build();

    private final Cache<Long, AtomicInteger> subscriptionFloodCounters = Caffeine.newBuilder()
            .expireAfterWrite(FLOOD_WINDOW)
            .maximumSize(20_000)
            .build();

    @org.springframework.beans.factory.annotation.Autowired
    public BotSecurityGate(StringRedisTemplate redis, io.micrometer.core.instrument.MeterRegistry meters) {
        this(redis);
        blacklistFailures = meters.counter("tec.security.blacklist.redis.errors");
    }

    public BotSecurityGate(StringRedisTemplate redis) {
        this(redis, System::nanoTime);
    }

    BotSecurityGate(StringRedisTemplate redis, java.util.function.LongSupplier nanoTime) {
        this.redis = redis;
        this.nanoTime = nanoTime;
    }

    public boolean isBlocked(long userId) {
        try {
            // Only a definitive negative Redis reply authorizes the operation.
            Boolean blocked = redis.hasKey(BLOCKED_KEY_PREFIX + userId);
            if (blocked != null) {
                return blocked;
            }
        } catch (org.springframework.dao.DataAccessException unavailable) {
            log.warn("Redis unavailable for blacklist check: denying protected bot operation");
        }
        if (blacklistFailures != null) {
            blacklistFailures.increment();
        }
        return true;
    }

    public boolean isAiFlooded(long userId) {
        return aiFloodCounters.get(userId, ignored -> new AtomicInteger()).incrementAndGet() > 10;
    }

    public boolean isSubscriptionFlooded(long userId) {
        return subscriptionFloodCounters.get(userId, ignored -> new AtomicInteger()).incrementAndGet() > 10;
    }

    public boolean isFlooded(long userId) {
        FloodBucket bucket = floodCounters.get(userId, key -> new FloodBucket(nanoTime.getAsLong()));
        return bucket.isFlooded(nanoTime.getAsLong());
    }
}
