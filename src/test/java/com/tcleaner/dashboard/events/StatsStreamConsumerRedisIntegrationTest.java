package com.tcleaner.dashboard.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisConnectionUtils;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class StatsStreamConsumerRedisIntegrationTest extends StatsStreamConsumerRedisTestSupport {
    @Test
    void validProfileIsPersistedBeforeAcknowledgement() {
        var record = pending(Map.of("payload", profilePayload()));
        consumer.onMessage(record);
        assertThat(users.findById(userId)).get().satisfies(user -> {
            assertThat(user.getUsername()).isEqualTo("alice");
            assertThat(user.getDisplayName()).isEqualTo("Alice");
        });
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void exportStartedIsPersistedAndAcknowledged() throws Exception {
        consumer.onMessage(pending(Map.of("payload", exportStartedPayload())));
        assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
            assertThat(event.getTaskId()).isEqualTo(taskId);
            assertThat(event.getBotUserId()).isEqualTo(userId);
            assertThat(event.getStatus()).isEqualTo(ExportStatus.QUEUED);
        });
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void staleExportStartedIsClaimedAndPersisted() throws Exception {
        var record = pending(Map.of("payload", exportStartedPayload()));
        makeStale(record);
        consumer.retryPending();
        assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
            assertThat(event.getTaskId()).isEqualTo(taskId);
            assertThat(event.getStatus()).isEqualTo(ExportStatus.QUEUED);
        });
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void absentIngestionServiceStillAcknowledgesEvent() {
        var emptyBeans = new DefaultListableBeanFactory();
        var noIngestion = emptyBeans.getBeanProvider(ExportEventIngestionService.class);
        var withoutIngestion = new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()),
                redis, props, noIngestion, scheduler);
        var record = pending(Map.of("payload", "{\"type\":\"export.started\","
                + "\"task_id\":\"task-no-svc\",\"ts\":\"2026-04-15T12:00:00Z\"}"));
        withoutIngestion.onMessage(record);
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void poisonMessagesAreAcknowledgedWithoutPersistingProfiles() {
        for (Map<String, String> value : java.util.List.of(
                Map.of("payload", "{broken"), Map.of("payload", "null"),
                Map.of("payload", "  "), Map.of("other", "x"))) {
            consumer.onMessage(pending(value));
            assertThat(pendingCount()).isZero();
            assertThat(users.findById(userId)).isEmpty();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
        }
    }

    @Test
    void failedDatabaseWriteStaysPendingAndSchedulesOnlyOneRetry() {
        trigger = "test_stats_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON bot_users WHEN NEW.bot_user_id = "
                + userId + " BEGIN SELECT RAISE(ABORT, 'database unavailable'); END");
        var record = pending(Map.of("payload", profilePayload()));
        consumer.onMessage(record);
        consumer.onMessage(record);
        assertThat(users.findById(userId)).isEmpty();
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
    }

    @Test
    void stalePendingRecordIsClaimedPersistedAndAcknowledged() {
        var record = pending(Map.of("payload", profilePayload()));
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XCLAIM",
                bytes(props.key()), bytes(props.group()), bytes("previous"), bytes("0"),
                bytes(record.getId().getValue()), bytes("IDLE"), bytes("31000")));
        consumer.retryPendingRecord(record.getId().getValue());
        assertThat(users.findById(userId)).isPresent();
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void freshPendingRecordIsNotClaimedAndGetsDelayedRetry() {
        var record = pending(Map.of("payload", profilePayload()));
        consumer.retryPendingRecord(record.getId().getValue());
        assertThat(users.findById(userId)).isEmpty();
        assertThat(pendingCount()).isEqualTo(1);
        var pending = stream.pending(props.key(), props.group(),
                Range.closed(record.getId().getValue(), record.getId().getValue()), 1).iterator().next();
        assertThat(pending.getConsumerName()).isEqualTo(props.consumer());
        assertThat(pending.getTotalDeliveryCount()).isEqualTo(1);
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
    }

    @Test
    void stoppedRedisConnectionSchedulesRetry() {
        factory.stop();
        try {
            consumer.retryPendingRecord("1-0");
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
        } finally {
            factory.start();
        }
    }

    @Test
    void recoveryClaimsStalePendingRecord() {
        var record = pending(Map.of("payload", profilePayload()));
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XCLAIM",
                bytes(props.key()), bytes(props.group()), bytes("previous"), bytes("0"),
                bytes(record.getId().getValue()), bytes("IDLE"), bytes("31000")));
        consumer.retryPending();
        assertThat(users.findById(userId)).isPresent();
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void recoveryLeavesFreshRecordsPendingAndSchedulesRetry() {
        pending(Map.of("payload", profilePayload()));
        consumer.retryPending();
        assertThat(users.findById(userId)).isEmpty();
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
    }

    @Test
    void recoveryOfFreshOrEmptyPendingListDoesNotAttemptClaim() {
        withClaimDenied(restricted -> {
            restricted.retryPending();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
            var record = pending(Map.of("payload", profilePayload()));
            restricted.retryPending();
            assertThat(pendingCount()).isEqualTo(1);
            var entry = stream.pending(props.key(), props.group(),
                    Range.closed(record.getId().getValue(), record.getId().getValue()), 1).iterator().next();
            assertThat(entry.getConsumerName()).isEqualTo(props.consumer());
            assertThat(entry.getTotalDeliveryCount()).isEqualTo(1);
            assertThat(users.findById(userId)).isEmpty();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
        });
    }

    @Test
    void startupDeduplicatesRecoveryAndReleasesGuardAfterRunning() throws InterruptedException {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        scheduler.execute(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            var first = pending(Map.of("payload", profilePayload()));
            makeStale(first);
            consumer.recoverPendingOnStartup();
            consumer.recoverPendingOnStartup();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(pendingCount()).isZero();
            assertThat(users.findById(userId)).isPresent();
        });
        var second = pending(Map.of("payload", profilePayload()));
        makeStale(second);
        consumer.recoverPendingOnStartup();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(pendingCount()).isZero());
    }

    @Test
    void invalidRecordIdsDoNotAccessStoppedRedisOrScheduleRetries() {
        factory.stop();
        try {
            consumer.retryPendingRecord(null);
            consumer.retryPendingRecord("");
            consumer.retryPendingRecord("   ");
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
        } finally {
            factory.start();
        }
    }

    @Test
    void lostReadReplySchedulesOnlyOneRecovery() throws Exception {
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                var live = proxyConsumer(proxyFactory);
                long started = System.nanoTime();
                live.recoverPendingAfterReadFailure();
                live.recoverPendingAfterReadFailure();
                var queue = scheduler.getScheduledThreadPoolExecutor().getQueue();
                assertThat(queue).hasSize(1);
                var scheduled = (java.util.concurrent.Delayed) queue.iterator().next();
                long remaining = scheduled.getDelay(TimeUnit.NANOSECONDS);
                assertThat(System.nanoTime() + remaining).isGreaterThanOrEqualTo(started + TimeUnit.SECONDS.toNanos(30));
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests()).isEmpty();
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void jsonNullIsAcknowledgedWithoutDispatchOrRetry() {
        var beans = new DefaultListableBeanFactory();
        beans.registerBeanDefinition("ingestion", new org.springframework.beans.factory.support.RootBeanDefinition(
                ExportEventIngestionService.class));
        beans.registerBeanDefinition("notifier", new org.springframework.beans.factory.support.RootBeanDefinition(
                com.tcleaner.bot.BotExportStatusNotifier.class));
        var live = new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()), redis, props,
                beans.getBeanProvider(ExportEventIngestionService.class),
                beans.getBeanProvider(com.tcleaner.bot.BotExportStatusNotifier.class), scheduler);
        live.onMessage(pending(Map.of("payload", " null ")));
        assertThat(pendingCount()).isZero();
        assertThat(beans.containsSingleton("ingestion")).isFalse();
        assertThat(beans.containsSingleton("notifier")).isFalse();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void disabledConsumerDoesNotAccessRedisOrScheduleRecoveryEvenAfterFailure() throws Exception {
        trigger = "test_stats_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON bot_users WHEN NEW.bot_user_id = "
                + userId + " BEGIN SELECT RAISE(ABORT, 'database unavailable'); END");
        var record = pending(Map.of("payload", profilePayload()));
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                var proxyRedis = new StringRedisTemplate(proxyFactory);
                proxyRedis.afterPropertiesSet();
                var disabled = new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()),
                        proxyRedis, new StatsStreamProperties(props.key(), props.group(), props.consumer(),
                        props.maxlen(), false), ingestion, scheduler);
                disabled.retryPending();
                disabled.retryPendingRecord(record.getId().getValue());
                disabled.recoverPendingOnStartup();
                disabled.recoverPendingAfterReadFailure();
                disabled.onMessage(record);
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests()).isEmpty();
                assertThat(pendingCount()).isEqualTo(1);
                assertThat(users.findById(userId)).isEmpty();
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
            } finally {
                proxyFactory.destroy();
            }
        }
    }

}
