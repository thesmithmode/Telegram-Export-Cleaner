package com.tcleaner.bot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotSecurityGateTest {

    private StringRedisTemplate redisMock;
    private ValueOperations<String, String> valueOpsMock;
    private BotSecurityGate gate;

    @BeforeEach
    void setUp() {
        redisMock = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        valueOpsMock = ops;
        when(redisMock.opsForValue()).thenReturn(valueOpsMock);

        gate = new BotSecurityGate(redisMock);
    }

    @Test
    void fullConfirmationCardHasAnIndependentBoundedBudget() {
        for (int i = 0; i < 24; i++) assertThat(gate.isConfirmationFlooded(51, 777)).isFalse();
        assertThat(gate.isConfirmationFlooded(51, 777)).isTrue();
        assertThat(gate.isConfirmationFlooded(51, 778)).isFalse();
        assertThat(gate.isConfirmationFlooded(52, 777)).isFalse();
        assertThat(gate.isFlooded(51)).isFalse();
    }

    @Nested
    @DisplayName("Redis blacklist")
    class Blacklist {

        @Test
        @DisplayName("isBlocked возвращает true если Redis содержит bot:blocked:{userId}")
        void blockedWhenKeyExists() {
            when(redisMock.hasKey("bot:blocked:42")).thenReturn(Boolean.TRUE);

            assertThat(gate.isBlocked(42L)).isTrue();
        }

        @Test
        @DisplayName("isBlocked возвращает false если ключа нет")
        void notBlockedWhenKeyAbsent() {
            when(redisMock.hasKey("bot:blocked:99")).thenReturn(Boolean.FALSE);

            assertThat(gate.isBlocked(99L)).isFalse();
        }

        @Test
        @DisplayName("isBlocked denies access if Redis returns no decision")
        void blockedOnNullRedisResponse() {
            when(redisMock.hasKey(anyString())).thenReturn(null);

            assertThat(gate.isBlocked(7L)).isTrue();
        }

        @Test
        @DisplayName("isBlocked не обращается к opsForValue")
        void doesNotUseOpsForValue() {
            when(redisMock.hasKey(anyString())).thenReturn(Boolean.FALSE);

            gate.isBlocked(5L);

            verify(redisMock, never()).opsForValue();
        }

        @Test
        @DisplayName("isBlocked denies access if Redis is unavailable")
        void failClosedOnRedisException() {
            when(redisMock.hasKey(anyString())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));

            assertThat(gate.isBlocked(8L)).isTrue();
        }
    }

    @Test
    void recordsMissingBlacklistDecisionsAndDeniesAccess() {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var observedGate = new BotSecurityGate(redisMock, registry);
        when(redisMock.hasKey("bot:blocked:9")).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        assertThat(observedGate.isBlocked(9L)).isTrue();
        assertThat(observedGate.isBlocked(10L)).isTrue();
        assertThat(observedGate.isBlocked(11L)).isTrue();
        verify(redisMock, never()).hasKey("bot:blocked:10");
        verify(redisMock, never()).hasKey("bot:blocked:11");
        assertThat(registry.get("tec.security.blacklist.redis.errors").counter().count()).isEqualTo(1);
    }

    @Test
    void slowBlacklistCheckHasBoundedWaitAndRecoversAfterBackoff() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var timedGate = new BotSecurityGate(redisMock, clock::get);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(redisMock.hasKey("bot:blocked:41")).thenAnswer(call -> {
            release.await();
            return false;
        });
        when(redisMock.hasKey("bot:blocked:43")).thenReturn(false);
        try {
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(2), () -> assertThat(timedGate.isBlocked(41L)).isTrue());
            assertThat(timedGate.isBlocked(42L)).isTrue();
            verify(redisMock, never()).hasKey("bot:blocked:42");
            assertThat(timedGate.claimBlacklistUnavailableNotice()).isTrue();
            assertThat(timedGate.claimBlacklistUnavailableNotice()).isFalse();
            clock.set(java.time.Duration.ofSeconds(1).toNanos());
            assertThat(timedGate.claimBlacklistUnavailableNotice()).isTrue();
            clock.set(java.time.Duration.ofSeconds(30).toNanos());
            assertThat(timedGate.isBlocked(43L)).isFalse();
            assertThat(timedGate.claimBlacklistUnavailableNotice()).isFalse();
        } finally {
            release.countDown();
            timedGate.stopBlacklistChecks();
        }
    }

    @Test
    void onlyOneCallerProbesRedisAndFailedProbeRenewsBackoff() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var timedGate = new BotSecurityGate(redisMock, clock::get);
        var probeStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseProbe = new java.util.concurrent.CountDownLatch(1);
        when(redisMock.hasKey("bot:blocked:41")).thenReturn(null);
        when(redisMock.hasKey("bot:blocked:42")).thenAnswer(call -> {
            probeStarted.countDown();
            releaseProbe.await();
            return null;
        });
        when(redisMock.hasKey("bot:blocked:44")).thenReturn(false);
        try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                assertThat(timedGate.isBlocked(41L)).isTrue();
                clock.set(java.time.Duration.ofSeconds(30).toNanos());
                var probe = callers.submit(() -> timedGate.isBlocked(42L));
                assertThat(probeStarted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(timedGate.isBlocked(43L)).isTrue();
                releaseProbe.countDown();
                assertThat(probe.get()).isTrue();
                assertThat(timedGate.isBlocked(43L)).isTrue();
                verify(redisMock, never()).hasKey("bot:blocked:43");
                clock.set(java.time.Duration.ofSeconds(60).toNanos());
                assertThat(timedGate.isBlocked(44L)).isFalse();
            } finally {
                releaseProbe.countDown();
                timedGate.stopBlacklistChecks();
            }
        }
    }

    @Test
    void aLateNegativeReplyCannotBypassAnOpenBreaker() throws Exception {
        var checking = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(redisMock.hasKey("bot:blocked:1")).thenAnswer(call -> {
            checking.countDown();
            release.await();
            return false;
        });
        when(redisMock.hasKey("bot:blocked:2")).thenReturn(null);
        try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = callers.submit(() -> gate.isBlocked(1L));
                assertThat(checking.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(gate.isBlocked(2L)).isTrue();
                release.countDown();
                assertThat(first.get()).isTrue();
            } finally {
                release.countDown();
                gate.stopBlacklistChecks();
            }
        }
    }

    @Test
    void aCheckThatCannotBeScheduledDoesNotAuthorizeWork() {
        gate.stopBlacklistChecks();
        assertThat(gate.isBlocked(41L)).isTrue();
        verify(redisMock, never()).hasKey(anyString());
    }

    @Test
    void aiLimiterIsSeparateFromNormalExportFloodProtection() {
        for (int i = 0; i < 10; i++) {
            assertThat(gate.isAiFlooded(100L)).isFalse();
        }
        assertThat(gate.isAiFlooded(100L)).isTrue();
        assertThat(gate.isAiFlooded(101L)).isFalse();
        assertThat(gate.isFlooded(100L)).isFalse();
    }

    @Test
    void subscriptionBudgetAllowsACompleteWizardAndStillCapsBursts() {
        for (int i = 0; i < 10; i++) {
            assertThat(gate.isSubscriptionFlooded(100L)).isFalse();
        }
        assertThat(gate.isSubscriptionFlooded(100L)).isTrue();
        assertThat(gate.isSubscriptionFlooded(101L)).isFalse();
        assertThat(gate.isAiFlooded(100L)).isFalse();
        assertThat(gate.isFlooded(100L)).isFalse();
    }

    @Nested
    @DisplayName("Flood limiter")
    class FloodLimiter {

        @Test
        void allowsEightActionsWithOneNewTokenPerSecond() {
            var clock = new java.util.concurrent.atomic.AtomicLong();
            var timedGate = new BotSecurityGate(redisMock, clock::get);
            for (int i = 0; i < 8; i++) {
                assertThat(timedGate.isFlooded(100L)).isFalse();
            }
            assertThat(timedGate.isFlooded(100L)).isTrue();
            clock.set(java.time.Duration.ofSeconds(1).toNanos());
            assertThat(timedGate.isFlooded(100L)).isFalse();
            assertThat(timedGate.isFlooded(100L)).isTrue();
        }

        @Test
        @DisplayName("разные userId независимы — flood одного не влияет на другого")
        void differentUsersAreIndependent() {
            gate.isFlooded(300L);
            gate.isFlooded(300L);
            gate.isFlooded(300L);
            gate.isFlooded(300L);

            assertThat(gate.isFlooded(301L)).isFalse();
        }

        @Test
        @DisplayName("isFlooded не трогает Redis")
        void doesNotTouchRedis() {
            gate.isFlooded(400L);
            gate.isFlooded(400L);
            gate.isFlooded(400L);
            gate.isFlooded(400L);

            verify(redisMock, never()).hasKey(anyString());
            verify(redisMock, never()).opsForValue();
        }
    }
}
