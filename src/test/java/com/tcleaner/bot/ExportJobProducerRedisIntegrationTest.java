package com.tcleaner.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.events.StatsStreamConsumer;
import com.tcleaner.dashboard.events.StatsStreamProperties;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.RedisScript;
import java.nio.charset.StandardCharsets;
import io.lettuce.core.ClientOptions;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.nio.file.Path;
import java.util.Properties;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
class ExportJobProducerRedisIntegrationTest extends ExportJobProducerRedisFixture {

    @Test
    void acceptsInteractiveAndScheduledJobsWithoutRunningWorker() throws Exception {
        String manual = producer.enqueue(userId, userId, 123L);
        taskIds.add(manual);
        String scheduled = producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                "2026-01-02T10:00:00", 123L, false);
        taskIds.add(scheduled);
        String manualPayload = redis.opsForValue().get("job_json:" + manual);
        String scheduledPayload = redis.opsForValue().get("job_json:" + scheduled);
        assertThat(manualPayload).contains(manual);
        assertThat(scheduledPayload).contains(scheduled);
        assertThat(redis.opsForList().range(queueName, 0, -1)).containsExactly(manualPayload);
        assertThat(redis.opsForList().range(queueName + "_subscription", 0, -1)).containsExactly(scheduledPayload);
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(manual);
        assertThat(redis.opsForValue().get("job_queue:" + scheduled)).isEqualTo(queueName + "_subscription");
        assertThat(redis.opsForValue().get("queue_msg_ref_state:" + manual)).isEqualTo("pending");
        assertThat(redis.getExpire("subscription:accepted:" + scheduled)).isGreaterThan(Duration.ofDays(7).toSeconds());
    }

    @Test
    void enqueueCreatesReservationPayloadAndQueueEntryTogether() throws Exception {
        long before = System.currentTimeMillis();
        String task = producer.enqueue(userId, userId, 123L);
        long after = System.currentTimeMillis();
        taskIds.add(task);
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(task);
        String payload = redis.opsForValue().get("job_json:" + task);
        assertThat(payload).contains(task);
        assertThat(new ObjectMapper().readTree(payload).path("enqueued_at_ms").asLong()).isBetween(before, after);
        assertThat(redis.opsForList().range(queueName, 0, -1)).containsExactly(payload);
        assertThat(redis.opsForValue().get("job_queue:" + task)).isEqualTo(queueName);
        assertThat(redis.opsForValue().get("queue_msg_ref_state:" + task)).isEqualTo("pending");
    }

    @Test
    void maintenanceRejectsBothQueuesWithoutReservingWork() {
        String key = ExportJobProducer.MAINTENANCE_KEY;
        redis.opsForValue().set(key, "1", Duration.ofSeconds(30));
        try {
            assertThat(producer.maintenanceSeconds()).isBetween(1L, 30L);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> producer.enqueue(userId, userId, 123L))
                    .isInstanceOf(ExportJobProducer.WorkerUnavailableException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    producer.enqueueSubscription(userId, userId, "@example", null, null, null, 123L))
                    .isInstanceOf(ExportJobProducer.WorkerUnavailableException.class);
            assertThat(redis.hasKey(activeExportKey())).isFalse();
            assertThat(redis.opsForList().size(queueName)).isZero();
            assertThat(redis.opsForList().size(queueName + "_subscription")).isZero();
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void invalidWorkerSessionDoesNotReserveAnExport() {
        String invalidKey = "worker:session_invalid";
        redis.opsForValue().set(invalidKey, "1", java.time.Duration.ofSeconds(30));
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> producer.enqueue(userId, userId, 123L))
                    .isInstanceOf(ExportJobProducer.WorkerUnavailableException.class);
            assertThat(redis.hasKey(activeExportKey())).isFalse();
            assertThat(redis.opsForList().size(queueName)).isZero();
        } finally {
            redis.delete(invalidKey);
        }
    }

    @Test
    void enqueueDoesNotReserveAnExportWithAFullQueue() {
        redis.opsForList().rightPushAll(queueName, java.util.Collections.nCopies(1000, "fixture"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> producer.enqueue(userId, userId, 123L))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class)
                .hasMessageContaining("заполнена");
        assertThat(redis.hasKey(activeExportKey())).isFalse();
        assertThat(redis.opsForList().size(queueName)).isEqualTo(1000L);
    }

    @Test
    void enqueueRejectsHighMemoryPressureAndLeavesRoomForActiveTerminalWrites() {
        RedisScript<?> script = (RedisScript<?>) ReflectionTestUtils.getField(ExportJobProducer.class, "ENQUEUE_INTERACTIVE");
        assertThat(script).isNotNull();
        String lua = script.getScriptAsString();
        assertThat(lua).contains("INFO', 'memory", "16777216", "0.20", "payload_bytes * 2");
        assertThat(lua.indexOf("if not has_memory_headroom")).isLessThan(lua.indexOf("redis.pcall('SET'"));
        originalMaxmemory = getRedisConfig("maxmemory");
        setRedisConfig("maxmemory", Long.toString(64L * 1024 * 1024));
        // A single large SET temporarily counts both the Redis input buffer
        // and the stored value. Fill incrementally to measure steady-state
        // pressure without exceeding maxmemory during test setup.
        String chunk = "x".repeat(256 * 1024);
        long target = 50L * 1024 * 1024;
        for (int i = 0; i < 250 && usedRedisMemory() < target; i++) {
            String key = "tec_test:memory_fixture:" + namespace + ":" + i;
            memoryFixtureKeys.add(key);
            redis.opsForValue().set(key, chunk);
        }
        assertThat(usedRedisMemory()).isBetween(target, 62L * 1024 * 1024);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> producer.enqueue(userId, userId, 123L))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class)
                .hasMessageContaining("Redis");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> producer.enqueueSubscription(userId, userId, "@memory_pressure",
                                null, null, null, 123L))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class)
                .hasMessageContaining("memory reserve");

        assertThat(redis.hasKey(activeExportKey())).isFalse();
        assertThat(redis.opsForList().size(queueName)).isZero();
        assertThat(redis.opsForList().size(queueName + "_subscription")).isZero();

        // The rejected admission does not consume headroom reserved for
        // completion/cancellation state and the terminal event.
        String completedKey = "job:completed:memory_reserve:" + namespace;
        String cancelledEventKey = "job:cancelled_event:memory_reserve:" + namespace;
        redis.opsForValue().set(completedKey, "1", Duration.ofHours(1));
        redis.opsForValue().set(cancelledEventKey, "1", Duration.ofHours(1));
        redis.opsForStream().add(statsStreamKey, Map.of("payload", "{}"));
        assertThat(redis.hasKey(completedKey)).isTrue();
        assertThat(redis.hasKey(cancelledEventKey)).isTrue();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
    }

    @Test
    void rejectsDuplicateExportWithoutReplacingTheFirstReservation() {
        String first = producer.enqueue(userId, userId, 123456789L);
        taskIds.add(first);
        assertThat(first).startsWith("export_");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> producer.enqueue(userId, userId, 987654321L))
                .isInstanceOf(IllegalStateException.class);
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(first);
        assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
        assertThat(redis.opsForList().index(queueName, 0)).isEqualTo(redis.opsForValue().get("job_json:" + first));
    }

    @Test
    void enqueueHandlesARejectedRedisTransaction() {
        String username = "tec_test_" + namespace;
        String password = UUID.randomUUID().toString();
        redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL",
                bytes("SETUSER"), bytes(username), bytes("reset"), bytes("on"), bytes(">" + password),
                bytes("~*"), bytes("+@all"), bytes("-rpush")));
        try {
            var config = new RedisStandaloneConfiguration(System.getenv("TEC_TEST_REDIS_HOST"),
                    Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")));
            config.setUsername(username);
            config.setPassword(password);
            var deniedFactory = new LettuceConnectionFactory(config);
            deniedFactory.afterPropertiesSet();
            try {
                var deniedRedis = new StringRedisTemplate(deniedFactory);
                deniedRedis.afterPropertiesSet();
                var deniedProducer = producer(deniedRedis, queueName, statsStreamKey);
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> deniedProducer.enqueue(userId, userId, "@channel"))
                        .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
                assertThat(redis.hasKey(activeExportKey())).isFalse();
                assertThat(redis.opsForList().size(queueName)).isZero();
            } finally {
                deniedFactory.destroy();
            }
        } finally {
            redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL", bytes("DELUSER"), bytes(username)));
        }
    }

    @Test
    void enqueueUsesDurablePayloadWhenRedisLosesTheReply() throws Exception {
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), Long.toString(userId))) {
            var proxyFactory = proxyConnectionFactory(proxy);
            try {
                var proxiedRedis = new StringRedisTemplate(proxyFactory);
                proxiedRedis.afterPropertiesSet();
                String taskId = producer(proxiedRedis, queueName, statsStreamKey).enqueue(userId, userId, "@channel");
                taskIds.add(taskId);
                assertThat(proxy.dropped()).isTrue();
                assertThat(taskId).isNotNull();
                assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(taskId);
                assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
                assertThat(redis.opsForList().index(queueName, 0)).isEqualTo(redis.opsForValue().get("job_json:" + taskId));
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void keepsOriginalFailureWhenItsRedisConfirmationAlsoFails() throws Exception {
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), Long.toString(userId), true)) {
            var proxyFactory = proxyConnectionFactory(proxy);
            try {
                var proxiedRedis = new StringRedisTemplate(proxyFactory);
                proxiedRedis.afterPropertiesSet();
                ExportJobProducer proxiedProducer = producer(proxiedRedis, queueName, statsStreamKey);
                RuntimeException thrown = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                        () -> proxiedProducer.enqueue(userId, userId, "@channel"));
                assertThat(proxy.dropped()).isTrue();
                assertThat(thrown.getSuppressed()).hasSize(1);
                assertThat(thrown.getSuppressed()[0]).isNotSameAs(thrown);
                String taskId = redis.opsForValue().get(activeExportKey());
                assertThat(taskId).isNotNull();
                taskIds.add(taskId);
                assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
                assertThat(redis.opsForValue().get("job_json:" + taskId)).isNotNull();
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void manualAndSubscriptionJobsUseTheirOwnLinkSettings() throws Exception {
        database.setPreferences(userId, null, true);
        taskIds.add(producer.enqueue(userId, userId, "@channel"));
        taskIds.add(producer.enqueueSubscription(userId, userId, "@channel", null, null, null, 5L, false));
        taskIds.add(producer.enqueueSubscription(userId, userId, "@channel", null, null, null, 6L, true));

        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(redis.opsForList().index(queueName, 0)).path("preserve_links").asBoolean()).isTrue();
        var scheduled = redis.opsForList().range(queueName + "_subscription", 0, -1);
        assertThat(scheduled).hasSize(2);
        assertThat(mapper.readTree(scheduled.get(0)).has("preserve_links")).isFalse();
        assertThat(mapper.readTree(scheduled.get(1)).path("preserve_links").asBoolean()).isTrue();
    }

    @Test
    void selectedLanguageTravelsWithInteractiveAndSubscriptionJobs() throws Exception {
        database.setPreferences(userId, "pt-BR", false);
        taskIds.add(producer.enqueue(userId, userId, "@channel"));
        taskIds.add(producer.enqueueSubscription(userId, userId, "@channel", null, null, null, 5L, false));
        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(redis.opsForList().index(queueName, 0)).path("language").asText()).isEqualTo("pt-BR");
        assertThat(mapper.readTree(redis.opsForList().index(queueName + "_subscription", 0))
                .path("language").asText()).isEqualTo("pt-BR");
    }

    @Test
    void enqueueSubscriptionPublishesStats() throws Exception {
        var publisher = new StatsStreamPublisher(redis, new ObjectMapper().registerModule(new JavaTimeModule()),
                new StatsStreamProperties(statsStreamKey, null, null, 100, true));
        var producerWithPublisher = producerWithPublisher(publisher);
        String taskId = producerWithPublisher.enqueueSubscription(userId, userId, "@statchan", 317,
                "2026-01-01", "2026-01-31", 10L);
        taskIds.add(taskId);
        var records = redis.opsForStream().range(statsStreamKey, Range.unbounded());
        assertThat(records).hasSize(1);
        var event = new ObjectMapper().readTree(String.valueOf(records.get(0).getValue().get("payload")));
        assertThat(event.path("topic_id").asInt()).isEqualTo(317);
        assertThat(event.path("task_id").asText()).isEqualTo(taskId);
    }

    @Test
    void publishStatsSwallowsException() {
        String username = "tec_test_" + namespace;
        String password = UUID.randomUUID().toString();
        redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL",
                bytes("SETUSER"), bytes(username), bytes("reset"), bytes("on"), bytes(">" + password),
                bytes("~*"), bytes("+@all"), bytes("-xadd")));
        try {
            var config = new RedisStandaloneConfiguration(System.getenv("TEC_TEST_REDIS_HOST"),
                    Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")));
            config.setUsername(username);
            config.setPassword(password);
            var deniedFactory = new LettuceConnectionFactory(config);
            deniedFactory.afterPropertiesSet();
            try {
                var deniedRedis = new StringRedisTemplate(deniedFactory);
                deniedRedis.afterPropertiesSet();
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        deniedRedis.opsForStream().add(statsStreamKey, Map.of("payload", "{}")))
                        .isInstanceOf(org.springframework.dao.DataAccessException.class);
                var publisher = new StatsStreamPublisher(deniedRedis, new ObjectMapper().registerModule(new JavaTimeModule()),
                        new StatsStreamProperties(statsStreamKey, null, null, 100, true));
                String taskId = producerWithPublisher(publisher).enqueue(userId, userId, "@stats_failure",
                        "2026-01-01", "2026-01-31");
                taskIds.add(taskId);
                assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
                assertThat(redis.opsForStream().size(statsStreamKey)).isZero();
            } finally {
                deniedFactory.destroy();
            }
        } finally {
            redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL", bytes("DELUSER"), bytes(username)));
        }
    }

    @Test
    void producerContainsRealAsyncPublisherRejection() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.register(AsyncPublisherConfiguration.class);
            context.registerBean("taskExecutor", org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class,
                    org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor::new);
            context.registerBean(StatsStreamPublisher.class, () -> new StatsStreamPublisher(redis,
                    new ObjectMapper().registerModule(new JavaTimeModule()),
                    new StatsStreamProperties(statsStreamKey, null, null, 100, true)));
            context.refresh();
            context.getBean(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class).shutdown();
            var publisher = context.getBean(StatsStreamPublisher.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> publisher.publish(null))
                    .isInstanceOf(org.springframework.core.task.TaskRejectedException.class);
            String taskId = producerWithPublisher(publisher).enqueue(userId, userId, "@stats_failure",
                    "2026-01-01", "2026-01-31");
            taskIds.add(taskId);
            assertThat(redis.opsForList().size(queueName)).isEqualTo(1);
            assertThat(redis.opsForStream().size(statsStreamKey)).isZero();
        }
    }

    @Test
    void subscriptionPayloadMetadataAndQueueAreWrittenTogether() throws Exception {
        RedisScript<?> script = (RedisScript<?>) ReflectionTestUtils.getField(ExportJobProducer.class, "ENQUEUE_SUBSCRIPTION");
        assertThat(script).isNotNull();
        assertThat(script.getScriptAsString()).contains("RPUSH", "SET', KEYS[1]", "SET', KEYS[2]",
                "INFO', 'memory", "16777216", "payload_bytes * 2");
        String taskId = producer.enqueueSubscription(userId, userId, "@anotherchannel", 317,
                "2026-02-01", "2026-02-28", 77L);
        taskIds.add(taskId);
        assertThat(taskId).startsWith("sub_");
        String payloadText = redis.opsForList().index(queueName + "_subscription", 0);
        assertThat(payloadText).isEqualTo(redis.opsForValue().get("job_json:" + taskId));
        assertThat(redis.opsForValue().get("job_queue:" + taskId)).isEqualTo(queueName + "_subscription");
        assertThat(redis.hasKey(activeExportKey())).isFalse();
        var payload = new ObjectMapper().readTree(payloadText);
        assertThat(payload.path("source").asText()).isEqualTo("subscription");
        assertThat(payload.path("topic_id").asInt()).isEqualTo(317);
        assertThat(payload.path("subscription_id").asLong()).isEqualTo(77L);
    }

    @Test
    void enqueueOverloadsWriteTheRequestedChatAndDates() throws Exception {
        String first = producer.enqueue(userId, userId, 100L);
        taskIds.add(first);
        redis.delete(activeExportKey());
        String second = producer.enqueue(userId, userId, 200L, "2026-01-01", "2026-01-31");
        taskIds.add(second);
        redis.delete(activeExportKey());
        String third = producer.enqueue(userId, userId, "@chan");
        taskIds.add(third);
        redis.delete(activeExportKey());
        String fourth = producer.enqueue(userId, userId, "@chan2", "2026-02-01", "2026-02-28");
        taskIds.add(fourth);
        assertThat(List.of(first, second, third, fourth)).allMatch(id -> id.startsWith("export_"));
        var queue = redis.opsForList().range(queueName, 0, -1);
        assertThat(queue).hasSize(4);
        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(queue.get(0)).path("chat_id").asLong()).isEqualTo(100L);
        assertThat(mapper.readTree(queue.get(1)).path("chat_id").asLong()).isEqualTo(200L);
        assertThat(mapper.readTree(queue.get(1)).path("from_date").asText()).isEqualTo("2026-01-01");
        assertThat(mapper.readTree(queue.get(1)).path("to_date").asText()).isEqualTo("2026-01-31");
        assertThat(mapper.readTree(queue.get(2)).path("chat_id").asText()).isEqualTo("@chan");
        assertThat(mapper.readTree(queue.get(3)).path("chat_id").asText()).isEqualTo("@chan2");
        assertThat(mapper.readTree(queue.get(3)).path("from_date").asText()).isEqualTo("2026-02-01");
        assertThat(mapper.readTree(queue.get(3)).path("to_date").asText()).isEqualTo("2026-02-28");
    }

    @Test
    void delayedWeeklyDispatchIsClampedAtTheCurrentUtcBoundary() throws Exception {
        long lockedOwner = userId + 1;
        String old = ExportAccess.firstFreeDate().minusDays(1) + "T12:00:00";
        String start = ExportAccess.firstFreeDate() + "T00:00:00";
        String taskId = producer.enqueueSubscription(lockedOwner, lockedOwner, "@channel", null, old, start, 5L, false);
        taskIds.add(taskId);
        String payload = redis.opsForList().index(queueName + "_subscription", 0);
        assertThat(new ObjectMapper().readTree(payload).path("from_date").asText()).isEqualTo(start);
        assertThat(payload).doesNotContain(old);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                producer.enqueueSubscription(lockedOwner, lockedOwner, "@channel", null, old, old, 5L, false))
                .isInstanceOf(ExportAccess.PremiumRequired.class);
        assertThat(redis.opsForList().size(queueName + "_subscription")).isEqualTo(1);
    }

    @Test
    void premiumBoundaryAcceptsStrictDateAndDateTimeWithoutAllowingInvalidOrMissingDates() {
        long lockedOwner = userId + 1;
        var firstFree = ExportAccess.firstFreeDate();
        String older = firstFree.minusDays(1).toString();
        String boundary = firstFree.toString();
        assertThat(database.access.requiresPremium(lockedOwner, older)).isTrue();
        assertThat(database.access.requiresPremium(lockedOwner, older + "T23:59:59")).isTrue();
        assertThat(database.access.requiresPremium(lockedOwner, boundary)).isFalse();
        assertThat(database.access.requiresPremium(lockedOwner, boundary + "T00:00:00")).isFalse();
        assertThat(database.access.requiresPremium(lockedOwner, null)).isTrue();
        assertThat(database.access.requiresPremium(userId, null)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> database.access.requiresPremium(lockedOwner, boundary + "garbage"))
                .isInstanceOf(java.time.format.DateTimeParseException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> database.access.requiresPremium(lockedOwner, boundary + "T00:00:00garbage"))
                .isInstanceOf(java.time.format.DateTimeParseException.class);
    }

    @Test
    void shorterExportWithoutAnOwnerOrChatDoesNotTouchRedis() throws Exception {
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture", null, null, null,
                "24h", null, null, null, null, null, null);
        var noChat = new com.tcleaner.ai.AiShorterExportService.Metadata(null, null, null, null,
                "24h", null, null, null, null, null, null);
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), "unused")) {
            var proxyFactory = proxyConnectionFactory(proxy);
            try {
                var proxiedRedis = new StringRedisTemplate(proxyFactory);
                proxiedRedis.afterPropertiesSet();
                var proxiedProducer = producer(proxiedRedis, queueName, statsStreamKey);
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> proxiedProducer.enqueueShorter(0, userId, source));
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                        () -> proxiedProducer.enqueueShorter(userId, userId, noChat));
                assertThat(proxy.commands()).isZero();
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void shorterExportPreservesTheOriginalSelectionInQueuedPayload() throws Exception {
        var metadata = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture", 8, 900, 1234,
                "30d", "2026-03-01", "2026-03-21", "include terms", "exclude terms", true, "recovery-7");
        String taskId = producer.enqueueShorter(userId, 99, metadata);
        taskIds.add(taskId);
        assertThat(taskId).startsWith("export_");
        var payload = new ObjectMapper().readTree(redis.opsForList().index(queueName, 0));
        assertThat(payload.path("chat_id").asText()).isEqualTo("@fixture");
        assertThat(payload.path("topic_id").asInt()).isEqualTo(8);
        assertThat(payload.path("limit").asInt()).isEqualTo(900);
        assertThat(payload.path("offset_id").asInt()).isEqualTo(1234);
        assertThat(payload.path("period_preset").asText()).isEqualTo("30d");
        assertThat(payload.path("from_date").asText()).isEqualTo("2026-03-01");
        assertThat(payload.path("to_date").asText()).isEqualTo("2026-03-21");
        assertThat(payload.path("keywords").asText()).isEqualTo("include terms");
        assertThat(payload.path("exclude_keywords").asText()).isEqualTo("exclude terms");
        assertThat(payload.path("recovery_id").asText()).isEqualTo("recovery-7");
        assertThat(payload.path("preserve_links").asBoolean()).isTrue();
    }

    @Test
    void shorterExportWithCachedSourceUsesExpressQueueAndPreservesExplicitFalse() throws Exception {
        database.setPreferences(userId, null, true);
        String chat = "@fixture_" + namespace;
        String canonical = "-" + userId;
        String canonicalKey = "canonical:" + chat;
        String rangesKey = "cache:ranges:" + canonical;
        memoryFixtureKeys.add(canonicalKey);
        memoryFixtureKeys.add(rangesKey);
        redis.opsForValue().set(canonicalKey, canonical);
        redis.opsForValue().set(rangesKey, "[[1, 200]]");
        var metadata = new com.tcleaner.ai.AiShorterExportService.Metadata(chat, null, null, null,
                "24h", "2026-03-01T00:00:00", "2026-03-02T00:00:00", null, null, false, "recovery-7");
        taskIds.add(producer.enqueueShorter(userId, userId, metadata));
        var payload = new ObjectMapper().readTree(redis.opsForList().index(queueName + "_express", 0));
        assertThat(payload.has("preserve_links")).isTrue();
        assertThat(payload.path("preserve_links").asBoolean()).isFalse();
        assertThat(payload.path("offset_id").asInt()).isZero();
        assertThat(payload.path("limit").asInt()).isZero();
    }

    @Test
    void retryAfterRedisAcceptedTheRunAndLostTheReplyCannotRequeueAConsumedJob() throws Exception {
        String first = producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                "2026-01-02T10:00:00", 123L, false);
        taskIds.add(first);
        String originalPayload = redis.opsForValue().get("job_json:" + first);
        long enqueuedAt = new ObjectMapper().readTree(originalPayload).path("enqueued_at_ms").asLong();
        assertThat(enqueuedAt).isPositive();
        assertThat(redis.opsForList().range(queueName + "_subscription", 0, -1)).containsExactly(originalPayload);
        assertThat(redis.opsForList().leftPop(queueName + "_subscription")).contains(first);
        redis.delete(List.of("job_json:" + first, "job_queue:" + first));
        String retry = producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                "2026-01-02T10:00:00", 123L, false);
        taskIds.add(retry);
        assertThat(retry).isEqualTo(first);
        assertThat(redis.getExpire("subscription:accepted:" + first)).isGreaterThan(Duration.ofDays(7).toSeconds());
        assertThat(redis.opsForList().size(queueName + "_subscription")).isZero();
        String next = producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-02T10:00:00",
                "2026-01-03T10:00:00", 123L, false);
        taskIds.add(next);
        assertThat(next).isNotEqualTo(first);
        assertThat(redis.opsForList().leftPop(queueName + "_subscription")).contains(next);
    }

    @Test
    void fullScheduleQueueRejectsRacingScheduler() {
        redis.opsForList().rightPushAll(queueName + "_subscription", java.util.Collections.nCopies(100, "test"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                taskIds.add(producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                        "2026-01-02T10:00:00", 123L, false)))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        assertThat(redis.opsForList().size(queueName + "_subscription")).isEqualTo(100);
    }

    @Test
    void stagedScheduleKeepsItsSlotUntilCompletionOrFloodWaitReturn() {
        String queue = queueName + "_subscription";
        String staging = queue + "_processing";
        redis.opsForList().rightPushAll(queue, java.util.Collections.nCopies(99, "test"));
        redis.opsForList().rightPush(staging, "running");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                taskIds.add(producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                        "2026-01-02T10:00:00", 123L, false)))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        assertThat(producer.getSubscriptionQueueLength()).isEqualTo(100);
        redis.opsForList().rightPopAndLeftPush(staging, queue);
        assertThat(redis.opsForList().size(queue)).isEqualTo(100);
        assertThat(redis.opsForList().leftPop(queue)).isEqualTo("running");
        taskIds.add(producer.enqueueSubscription(userId, userId, "@fixture", 42, "2026-01-01T10:00:00",
                "2026-01-02T10:00:00", 123L, false));
        assertThat(producer.getSubscriptionQueueLength()).isEqualTo(100);
    }
}
