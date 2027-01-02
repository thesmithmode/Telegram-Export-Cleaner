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
class ExportJobProducerQueueIntegrationTest extends ExportJobProducerRedisFixture {

    @Test
    void rankIncludesPriorityJobsButNotSubscriptionsOrLaterArrivals() {
        seedQueuedExport("earlier");
        String task = seedQueuedExport("target");
        seedQueuedExport("later");
        redis.opsForList().rightPush(queueName + "_subscription", "background");
        redis.opsForList().rightPush(queueName + "_express", "priority");
        assertThat(producer.getUserQueuePosition(task)).isEqualTo(3);
        String payload = redis.opsForValue().get("job_json:" + task);
        redis.opsForList().remove(queueName, 1, payload);
        assertThat(producer.getUserQueuePosition(task)).isZero();
        redis.opsForValue().set("job_queue:" + task, queueName + "_express");
        redis.opsForList().rightPush(queueName + "_express", payload);
        assertThat(producer.getUserQueuePosition(task)).isEqualTo(ExportJobProducer.EXPRESS_POSITION);
        redis.delete("job_json:" + task);
        assertThat(producer.getUserQueuePosition(task)).isZero();
    }

    @Test
    void replayOfInitialReferencePreservesTheCurrentCard() {
        String task = seedQueuedExport("reference");
        assertThat(producer.storeQueueMsgId(task, userId, 17)).isTrue();
        assertThat(producer.storeQueueMsgIdIfCurrent(userId, task, userId, 18)).isTrue();
        // The stale caller must know that its own card is not the active one.
        assertThat(producer.storeQueueMsgId(task, userId, 17)).isFalse();
        assertThat(producer.getQueueMessageRef(task).messageId()).isEqualTo(18);
    }

    @Test
    void queueSizesHandleQueuedRedisCommandsAndIndependentBacklogs() {
        redis.opsForList().rightPushAll(queueName, "interactive", "interactive2");
        redis.opsForList().rightPushAll(queueName + "_express", "express");
        redis.opsForList().rightPushAll(queueName + "_subscription", "a", "b", "c");
        redis.opsForList().rightPushAll(queueName + "_subscription_processing", "d", "e");
        assertThat(producer.getSubscriptionQueueLength()).isEqualTo(5);
        assertThat(producer.getUserQueueLength()).isEqualTo(3);
        assertThat(producer.getQueueLength()).isEqualTo(6);
        assertThat(redis.hasKey("active_processing_job")).isFalse();
        try {
            redis.opsForValue().set("active_processing_job", namespace, Duration.ofMinutes(1));
            assertThat(producer.hasActiveProcessingJob()).isTrue();
        } finally {
            redis.delete("active_processing_job");
        }
        assertThat(producer.hasActiveProcessingJob()).isFalse();
        redis.execute(new org.springframework.data.redis.core.SessionCallback<Void>() {
            @Override public <K, V> Void execute(org.springframework.data.redis.core.RedisOperations<K, V> ops) {
                ops.multi();
                assertThat(producer.getQueueLength()).isZero();
                assertThat(producer.getUserQueueLength()).isZero();
                assertThat(producer.getSubscriptionQueueLength()).isZero();
                assertThat(producer.hasActiveProcessingJob()).isFalse();
                ops.discard();
                return null;
            }
        });
    }

    @Test
    void activeExportReadsRealQueueAndTerminalState() {
        assertThat(producer.getActiveExport(userId)).isNull();
        String task = newTaskId("active_states");
        redis.opsForValue().set(activeExportKey(), task);
        redis.opsForValue().set("job:processing:" + task, "1");
        assertThat(producer.getActiveExport(userId)).isEqualTo(task);
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(task);
        redis.delete("job:processing:" + task);
        redis.opsForValue().set("job_json:" + task, "payload");
        redis.opsForList().rightPush(queueName, "payload");
        assertThat(producer.getActiveExport(userId)).isEqualTo(task);
        redis.delete(queueName);
        redis.opsForList().rightPushAll(queueName + "_express", "payload", "other");
        assertThat(producer.getActiveExport(userId)).isEqualTo(task);
        redis.delete(queueName + "_express");
        redis.opsForList().rightPush(queueName + "_processing", "payload");
        assertThat(producer.getActiveExport(userId)).isEqualTo(task);
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(task);
        redis.delete(queueName + "_processing");
        for (String prefix : List.of("job:completed:", "job:failed:", "job:cancelled_event:")) {
            redis.opsForValue().set(activeExportKey(), task);
            redis.opsForValue().set(prefix + task, "1");
            assertThat(producer.getActiveExport(userId)).isNull();
            assertThat(redis.hasKey(activeExportKey())).isFalse();
            redis.delete(prefix + task);
        }
        redis.delete("job_json:" + task);
        redis.opsForValue().set(activeExportKey(), task);
        assertThat(producer.getActiveExport(userId)).isNull();
        assertThat(redis.hasKey(activeExportKey())).isFalse();
        redis.opsForValue().set(activeExportKey(), task);
        redis.opsForList().rightPushAll(queueName, "one", "two", "three", "four", "five");
        assertThat(producer.getActiveExport(userId)).isNull();
        assertThat(redis.hasKey(activeExportKey())).isFalse();
    }

    @Test
    void queueProgressRequiresCurrentLiveTaskAndMatchingMessageOnRealRedis() {
        String task = newTaskId("progress");
        redis.opsForValue().set(activeExportKey(), task);
        redis.opsForValue().set("queue_msg:" + task, userId + ":45");
        assertThat(producer.isQueueProgressAllowed(userId, task, userId, 45)).isTrue();
        redis.opsForValue().set(activeExportKey(), newTaskId("progress_new"));
        assertThat(producer.isQueueProgressAllowed(userId, task, userId, 45)).isFalse();
        redis.opsForValue().set(activeExportKey(), task);
        for (String prefix : List.of("cancel_export:", "job:completed:", "job:failed:", "job:cancelled_event:")) {
            redis.opsForValue().set(prefix + task, "1");
            assertThat(producer.isQueueProgressAllowed(userId, task, userId, 45)).isFalse();
            redis.delete(prefix + task);
        }
        redis.opsForValue().set("queue_msg:" + task, userId + ":46");
        assertThat(producer.isQueueProgressAllowed(userId, task, userId, 45)).isFalse();
    }

    @Test
    void cacheLookupReadsCanonicalDirectEmptyAndMissingRanges() {
        String chat = "@tec_" + namespace;
        String canonical = "tec_" + namespace;
        String canonicalKey = "canonical:" + chat;
        String rangesKey = "cache:ranges:" + canonical;
        String directKey = "cache:ranges:" + chat;
        memoryFixtureKeys.addAll(List.of(canonicalKey, rangesKey, directKey));
        redis.opsForValue().set(canonicalKey, canonical);
        redis.opsForValue().set(rangesKey, "[1,100]");
        assertThat(producer.isLikelyCached(chat)).isTrue();
        redis.delete(canonicalKey);
        redis.opsForValue().set(directKey, "[50,200]");
        assertThat(producer.isLikelyCached(chat)).isTrue();
        redis.opsForValue().set(directKey, "[]");
        assertThat(producer.isLikelyCached(chat)).isFalse();
        redis.delete(directKey);
        assertThat(producer.isLikelyCached(chat)).isFalse();
    }

    @Test
    void terminalMarkersRequireBothCancellationRecords() {
        String task = newTaskId("markers");
        redis.opsForValue().set("job:completed:" + task, "1");
        assertThat(producer.isJobCompleted(task)).isTrue();
        redis.opsForValue().set("job:cancelled_event:" + task, "1");
        assertThat(producer.isJobCancelled(task)).isTrue();
        redis.delete("job:completed:" + task);
        assertThat(producer.isJobCancelled(task)).isFalse();
    }

    @Test
    void messageReferenceValidationAndFinalityUseRealRedis() {
        String task = newTaskId("reference_states");
        String key = "queue_msg:" + task;
        String state = "queue_msg_ref_state:" + task;
        assertThat(producer.getQueueMessageRef(task)).isNull();
        for (String invalid : List.of("", " ", ":12", "12:", "x:12", "12:x")) {
            redis.opsForValue().set(key, invalid);
            assertThat(producer.getQueueMessageRef(task)).isNull();
        }
        redis.opsForValue().set(key, "123:45");
        assertThat(producer.getQueueMessageRef(task)).isEqualTo(new ExportJobProducer.QueueMessageRef(123L, 45));
        redis.delete(key);
        assertThat(producer.isQueueMessageRefFinal(task)).isTrue();
        redis.opsForValue().set(state, "pending");
        assertThat(producer.isQueueMessageRefFinal(task)).isFalse();
        assertThat(producer.markQueueMessageRefFinal(task, false)).isFalse();
        redis.opsForValue().set(state, "missing_final");
        assertThat(producer.isQueueMessageRefFinal(task)).isTrue();
        redis.delete(state);
        assertThat(producer.isQueueMessageRefFinal(task)).isTrue();
        redis.opsForValue().set(activeExportKey(), task);
        assertThat(producer.storeQueueMsgIdIfCurrent(userId, task, 123L, 45)).isTrue();
        assertThat(redis.opsForValue().get(key)).isEqualTo("123:45");
        redis.delete(key);
        assertThat(producer.isQueueMessageRefFinal(task)).isTrue();
        String second = newTaskId("reference_store");
        assertThat(producer.storeQueueMsgId(second, 99L, 42)).isTrue();
        assertThat(redis.opsForValue().get("queue_msg:" + second)).isEqualTo("99:42");
        assertThat(redis.opsForValue().get("queue_msg_ref_state:" + second)).isEqualTo("stored");
    }

    @Test
    void queueLengthsIncludeOnlyTheirIntendedQueues() {
        redis.opsForList().rightPushAll(queueName, "1", "2");
        redis.opsForList().rightPushAll(queueName + "_express", "1", "2", "3");
        redis.opsForList().rightPush(queueName + "_subscription", "1");
        assertThat(producer.getQueueLength()).isEqualTo(6L);
        assertThat(producer.getUserQueueLength()).isEqualTo(5L);
    }

    @Test
    void redisWrongTypeFailuresAreContainedForReadsAndWrites() {
        String task = newTaskId("wrong_type");
        redis.opsForValue().set(activeExportKey(), task);
        redis.opsForList().rightPush("queue_msg:" + task, "not a string");
        assertThat(producer.isQueueProgressAllowed(userId, task, userId, 45)).isFalse();
        assertThat(producer.storeQueueMsgId(task, userId, 45)).isFalse();
        String chat = "@broken_" + namespace;
        String key = "canonical:" + chat;
        memoryFixtureKeys.add(key);
        redis.opsForList().rightPush(key, "not a string");
        assertThat(producer.isLikelyCached(chat)).isFalse();
    }

    @Test
    void lostMessageReferenceWriteReplyRetriesAgainstRedis() throws Exception {
        String task = newTaskId("reference_lost_reply");
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), task)) {
            var proxyFactory = proxyConnectionFactory(proxy);
            try {
                var proxiedRedis = new StringRedisTemplate(proxyFactory);
                proxiedRedis.afterPropertiesSet();
                assertThat(producer(proxiedRedis, queueName, statsStreamKey)
                        .storeQueueMsgId(task, userId, 42)).isTrue();
                assertThat(proxy.dropped()).isTrue();
                assertThat(proxy.commands()).isGreaterThan(1);
            } finally {
                proxyFactory.destroy();
            }
        }
        assertThat(redis.opsForValue().get("queue_msg:" + task)).isEqualTo(userId + ":42");
        assertThat(redis.opsForValue().get("queue_msg_ref_state:" + task)).isEqualTo("stored");
    }

    @Test
    void unavailableRedisDoesNotConfirmTerminalMarkers() throws Exception {
        int port;
        try (var listener = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = listener.getLocalPort();
        }
        var config = LettuceClientConfiguration.builder()
                .clientOptions(ClientOptions.builder().autoReconnect(false).build())
                .commandTimeout(Duration.ofSeconds(1)).build();
        var unavailableFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port), config);
        unavailableFactory.afterPropertiesSet();
        try {
            var unavailable = new StringRedisTemplate(unavailableFactory);
            unavailable.afterPropertiesSet();
            var disconnected = producer(unavailable, queueName, statsStreamKey);
            String task = newTaskId("unavailable");
            assertThat(disconnected.isJobCompleted(task)).isFalse();
            assertThat(disconnected.isJobCancelled(task)).isFalse();
        } finally {
            unavailableFactory.destroy();
        }
    }

}
