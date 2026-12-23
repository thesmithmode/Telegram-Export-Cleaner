package com.tcleaner.bot;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class BotSecurityGate {

    private static final Logger log = LoggerFactory.getLogger(BotSecurityGate.class);

    private static final String BLOCKED_KEY_PREFIX = "bot:blocked:";
    private static final int FLOOD_CAPACITY = 8;
    private static final long NANOS_PER_TOKEN = Duration.ofSeconds(1).toNanos();
    private static final Duration FLOOD_WINDOW = Duration.ofSeconds(5);
    private static final long BLACKLIST_BACKOFF_NANOS = Duration.ofSeconds(30).toNanos();
    private static final long BLACKLIST_TIMEOUT_MILLIS = 500;

    private final StringRedisTemplate redis;
    private final java.util.function.LongSupplier nanoTime;
    private io.micrometer.core.instrument.Counter blacklistFailures;
    private final ThreadPoolExecutor blacklistChecks = new ThreadPoolExecutor(
            0, 16, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Thread.ofVirtual().name("bot-blacklist-", 0).factory());
    private final Object blacklistLock = new Object();
    private boolean blacklistOpen;
    private long blacklistProbeAt;
    private boolean blacklistProbing;
    private boolean blacklistNoticeSent;
    private long nextBlacklistNoticeAt;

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

    private record ConfirmationCard(long owner, int message) {}

    private final Cache<ConfirmationCard, AtomicInteger> confirmationCounters = Caffeine.newBuilder()
            .expireAfterWrite(FLOOD_WINDOW)
            .maximumSize(20_000)
            .build();

    boolean isConfirmationFlooded(long owner, int message) {
        // Leave room for accidental double taps without spending the ordinary command budget.
        return confirmationCounters.get(new ConfirmationCard(owner, message), ignored -> new AtomicInteger())
                .incrementAndGet() > BotKeyboards.CONFIRMATION_CARD_SIZE + 4;
    }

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
        boolean probe;
        synchronized (blacklistLock) {
            probe = blacklistOpen;
            if (probe) {
                if (blacklistProbing || nanoTime.getAsLong() - blacklistProbeAt < 0) {
                    return true;
                }
                blacklistProbing = true;
            }
        }
        try {
            // Only a definitive negative Redis reply authorizes the operation.
            // A timed-out operation still occupies one of the bounded Redis
            // slots until the driver returns. Never pile up background checks.
            Boolean blocked = blacklistChecks.submit(() -> redis.hasKey(BLOCKED_KEY_PREFIX + userId))
                    .get(BLACKLIST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            if (blocked != null) {
                synchronized (blacklistLock) {
                    if (probe) {
                        blacklistOpen = false;
                        blacklistProbing = false;
                        blacklistNoticeSent = false;
                    } else if (blacklistOpen) {
                        // This request started before the breaker opened.
                        return true;
                    }
                }
                return blocked;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RejectedExecutionException overloaded) {
            if (!probe) {
                return true;
            }
        } catch (ExecutionException | TimeoutException unavailable) {
            // Keep the backend error out of bot responses and logs.
        }
        if (blacklistFailures != null) {
            blacklistFailures.increment();
        }
        synchronized (blacklistLock) {
            if (!blacklistOpen || probe) {
                blacklistProbeAt = nanoTime.getAsLong() + BLACKLIST_BACKOFF_NANOS;
                blacklistOpen = true;
                blacklistProbing = false;
                log.warn("Redis unavailable for blacklist check: denying protected bot operations temporarily");
            }
        }
        return true;
    }

    boolean claimBlacklistUnavailableNotice() {
        synchronized (blacklistLock) {
            long now = nanoTime.getAsLong();
            if (!blacklistOpen || (blacklistNoticeSent && now - nextBlacklistNoticeAt < 0)) {
                return false;
            }
            blacklistNoticeSent = true;
            nextBlacklistNoticeAt = now + NANOS_PER_TOKEN;
            return true;
        }
    }

    @jakarta.annotation.PreDestroy
    void stopBlacklistChecks() {
        blacklistChecks.shutdownNow();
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
