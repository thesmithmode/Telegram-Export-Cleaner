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

class StatsStreamConsumerRecoveryIntegrationTest extends StatsStreamConsumerRedisTestSupport {
    @Test
    void stoppedSchedulerDoesNotKeepRecoveryGuardLocked() {
        scheduler.shutdown();
        var logs = captureConsumerLogs();
        try {
            consumer.recoverPendingOnStartup();
            var guard = (AtomicBoolean) ReflectionTestUtils.getField(consumer, "recoveryScheduled");
            assertThat(guard).isNotNull();
            assertThat(guard.get()).isFalse();
            consumer.recoverPendingOnStartup();
            assertThat(guard.get()).isFalse();
            assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("Не удалось запланировать recovery")
                            && message.contains(props.key()))).hasSize(2);
        } finally {
            stopCapturingConsumerLogs(logs);
        }
    }

    @Test
    void databaseFailureCanBeRetriedAfterRecovery() {
        trigger = "test_stats_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON bot_users WHEN NEW.bot_user_id = "
                + userId + " BEGIN SELECT RAISE(ABORT, 'database unavailable'); END");
        var record = pending(Map.of("payload", profilePayload()));
        consumer.onMessage(record);
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(users.findById(userId)).isEmpty();

        jdbc.execute("DROP TRIGGER " + trigger);
        trigger = null;
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XCLAIM",
                bytes(props.key()), bytes(props.group()), bytes("previous"), bytes("0"),
                bytes(record.getId().getValue()), bytes("IDLE"), bytes("31000")));
        consumer.retryPendingRecord(record.getId().getValue());
        assertThat(users.findById(userId)).isPresent();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void scheduledRecordRetryClaimsKnownExportAndAcknowledgesAfterDatabaseRecovery() throws Exception {
        trigger = "test_stats_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON export_events WHEN NEW.task_id = '"
                + taskId + "' BEGIN SELECT RAISE(ABORT, 'database unavailable'); END");
        var record = pending(Map.of("payload", exportStartedPayload()));
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                var retrying = proxyConsumer(proxyFactory);
                retrying.onMessage(record);
                assertThat(events.findByTaskId(taskId)).isEmpty();
                assertThat(pendingCount()).isEqualTo(1);
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
                jdbc.execute("DROP TRIGGER " + trigger);
                trigger = null;
                makeStale(record);
                Runnable scheduled = scheduler.getScheduledThreadPoolExecutor().getQueue().iterator().next();
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue().remove(scheduled)).isTrue();
                scheduled.run();
                assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
                    assertThat(event.getTaskId()).isEqualTo(taskId);
                    assertThat(event.getStatus()).isEqualTo(ExportStatus.QUEUED);
                });
                assertThat(pendingCount()).isZero();
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests()).anyMatch(request -> request.contains("\r\nXCLAIM\r\n")
                        && request.contains(record.getId().getValue()));
                assertThat(proxy.requests()).anyMatch(request -> request.contains("\r\nXACK\r\n")
                        && request.contains(record.getId().getValue()));
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void acknowledgementFailureLeavesRecordPendingAndSchedulesRetry() {
        var record = pending(Map.of("payload", "{broken"));
        String saved = props.key() + ":saved";
        redis.rename(props.key(), saved);
        try {
            redis.opsForValue().set(props.key(), "wrong type");
            consumer.onMessage(record);
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
        } finally {
            redis.delete(props.key());
            redis.rename(saved, props.key());
        }
        assertThat(pendingCount()).isEqualTo(1);
    }

    @Test
    void stoppedSchedulerDoesNotKeepRecordRetryGuardLocked() {
        trigger = "test_stats_fail_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON bot_users WHEN NEW.bot_user_id = "
                + userId + " BEGIN SELECT RAISE(ABORT, 'database unavailable'); END");
        var record = pending(Map.of("payload", profilePayload()));
        scheduler.shutdown();
        var logs = captureConsumerLogs();
        try {
            consumer.onMessage(record);
            assertThat((java.util.Set<?>) ReflectionTestUtils.getField(consumer, "scheduledRecordRetries")).isEmpty();
            consumer.onMessage(record);
            assertThat((java.util.Set<?>) ReflectionTestUtils.getField(consumer, "scheduledRecordRetries")).isEmpty();
            assertThat(pendingCount()).isEqualTo(1);
            assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("Не удалось запланировать адресный retry")
                            && message.contains(props.key()))).hasSize(2);
        } finally {
            stopCapturingConsumerLogs(logs);
        }
    }

    @Test
    void queuedPendingCommandReturnsNullAndSchedulesRecovery() {
        var connection = RedisConnectionUtils.bindConnection(factory);
        try {
            connection.multi();
            consumer.retryPending();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
            assertThat(connection.exec()).hasSize(1);
        } finally {
            RedisConnectionUtils.unbindConnection(factory);
        }
    }

    @Test
    void queuedClaimAndPendingCommandsReturnNullWithoutSchedulingAnotherRetry() {
        var connection = RedisConnectionUtils.bindConnection(factory);
        try {
            connection.multi();
            consumer.retryPendingRecord("1-0");
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
            assertThat(connection.exec()).hasSize(2);
        } finally {
            RedisConnectionUtils.unbindConnection(factory);
        }
    }

    @Test
    void fullPendingPageContinuesExclusivelyAfterLastIdWithoutStarvingTail() throws Exception {
        MapRecord<String, String, String> lastFirstPage = null;
        for (int index = 0; index < 100; index++) {
            lastFirstPage = pending(Map.of("payload", profilePayload()));
        }
        String boundary = lastFirstPage.getId().getValue();
        var tail = pending(Map.of("payload", profilePayload()));
        makeStale(tail);
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                proxyConsumer(proxyFactory).retryPending();
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    assertThat(users.findById(userId)).isPresent();
                    assertThat(stream.pending(props.key(), props.group()).getTotalPendingMessages()).isEqualTo(100);
                });
                assertThat(proxy.failure()).isNull();
                var pendingRequests = proxy.requests().stream()
                        .filter(request -> request.contains("\r\nXPENDING\r\n")).toList();
                assertThat(pendingRequests).hasSize(2);
                assertThat(pendingRequests.get(1)).contains("\r\n(" + boundary + "\r\n");
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void retryOfAcknowledgedOrInvalidRecordDoesNotScheduleWork() {
        var record = pending(Map.of("payload", "null"));
        consumer.onMessage(record);
        consumer.retryPendingRecord(record.getId().getValue());
        consumer.retryPendingRecord(null);
        consumer.retryPendingRecord("");
        consumer.retryPendingRecord("   ");
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void emptyRecoveryDoesNotScheduleWork() {
        consumer.retryPending();
        assertThat(pendingCount()).isZero();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }

    @Test
    void acknowledgedBetweenPendingAndClaimIsScheduledForAddressedRetry() throws Exception {
        var record = pending(Map.of("payload", profilePayload()));
        makeStale(record);
        var acknowledged = new AtomicBoolean();
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {
                    if (request.contains("\r\nXPENDING\r\n") && request.contains(props.key())
                            && acknowledged.compareAndSet(false, true)) {
                        stream.acknowledge(props.key(), props.group(), record.getId());
                    }
                })) {
            var proxyFactory = proxyFactory(proxy);
            try {
                proxyConsumer(proxyFactory).retryPending();
                assertThat(proxy.failure()).isNull();
                assertThat(acknowledged).isTrue();
                assertThat(proxy.requests()).anyMatch(request -> request.contains("\r\nXCLAIM\r\n")
                        && request.contains(record.getId().getValue()));
                assertThat(pendingCount()).isZero();
                assertThat(users.findById(userId)).isEmpty();
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void recordClaimRaceAfterMinimumIdleSchedulesAnotherRetry() throws Exception {
        var record = pending(Map.of("payload", profilePayload()));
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
        var adjusted = new AtomicBoolean();
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {
                    if (request.contains("\r\nXCLAIM\r\n") && request.contains(props.key())
                            && adjusted.compareAndSet(false, true)) {
                        makeStale(record);
                    }
                })) {
            var proxyFactory = proxyFactory(proxy);
            try {
                proxyConsumer(proxyFactory).retryPendingRecord(record.getId().getValue());
                assertThat(proxy.failure()).isNull();
                assertThat(adjusted).isTrue();
                assertThat(proxy.requests()).anyMatch(request -> request.contains("\r\nXPENDING\r\n")
                        && request.contains(record.getId().getValue()));
                assertThat(pendingCount()).isEqualTo(1);
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
            } finally {
                proxyFactory.destroy();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void stoppedRedisDuringRecoverySchedulesOneDelayedAttempt() {
        factory.stop();
        try {
            consumer.retryPending();
            consumer.retryPending();
            assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).hasSize(1);
        } finally {
            factory.start();
        }
    }

}
