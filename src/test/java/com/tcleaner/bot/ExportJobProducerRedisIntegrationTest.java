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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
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
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Properties;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExportJobProducerRedisIntegrationTest {

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private ExportJobProducer producer;
    private String namespace;
    private String queueName;
    private String statsStreamKey;
    private String originalMaxmemory;
    private final Set<String> memoryFixtureKeys = new LinkedHashSet<>();
    private long userId;
    private final Set<String> taskIds = new LinkedHashSet<>();

    @BeforeEach
    void setUp() {
        String redisHost = System.getenv("TEC_TEST_REDIS_HOST");
        String redisPort = System.getenv("TEC_TEST_REDIS_PORT");
        Assumptions.assumeTrue(redisHost != null && !redisHost.isBlank()
                        && redisPort != null && !redisPort.isBlank(),
                "Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to opt in to a dedicated test Redis");

        namespace = UUID.randomUUID().toString().replace("-", "");
        queueName = "tec_test_export_" + namespace;
        statsStreamKey = "tec_test:stats:" + namespace;
        userId = Long.parseUnsignedLong(namespace.substring(0, 15), 16);
        RedisStandaloneConfiguration redisConfiguration = new RedisStandaloneConfiguration(
                redisHost, Integer.parseInt(redisPort));
        factory = new LettuceConnectionFactory(redisConfiguration);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        producer = producer(redis, queueName, statsStreamKey);
    }

    @AfterEach
    void tearDown() {
        if (redis != null) {
            if (!memoryFixtureKeys.isEmpty()) {
                redis.delete(memoryFixtureKeys);
            }
            if (originalMaxmemory != null) {
                setRedisConfig("maxmemory", originalMaxmemory);
            }
            taskIds.forEach(taskId -> redis.opsForSet().remove("staging:jobs", taskId));
            List<String> ownedKeys = new ArrayList<>();
            for (String taskId : taskIds) {
                ownedKeys.add("job_json:" + taskId);
                ownedKeys.add("subscription:accepted:" + taskId);
                ownedKeys.add("job_queue:" + taskId);
                ownedKeys.add("queue_msg:" + taskId);
                ownedKeys.add("queue_msg_ref_state:" + taskId);
                ownedKeys.add("job:processing:" + taskId);
                ownedKeys.add("job:completed:" + taskId);
                ownedKeys.add("job:failed:" + taskId);
                ownedKeys.add("job:sending:" + taskId);
                ownedKeys.add("job:delivery-started:" + taskId);
                ownedKeys.add("recovery:review:blocked:" + taskId);
                ownedKeys.add("cancel_export:" + taskId);
                ownedKeys.add("job:cancelled_event:" + taskId);
                ownedKeys.add("staging:meta:" + taskId);
            }
            ownedKeys.add("job:completed:memory_reserve:" + namespace);
            ownedKeys.add("job:cancelled_event:memory_reserve:" + namespace);
            ownedKeys.add("active_export:" + userId);
            ownedKeys.add(queueName);
            ownedKeys.add(queueName + "_express");
            ownedKeys.add(queueName + "_processing");
            ownedKeys.add(queueName + "_subscription");
            ownedKeys.add(queueName + "_subscription_processing");
            ownedKeys.add(statsStreamKey);
            redis.delete(ownedKeys);
        }
        if (factory != null) {
            factory.destroy();
        }
    }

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

    private long usedRedisMemory() {
        Properties memory = redis.execute((RedisCallback<Properties>) connection ->
                connection.serverCommands().info("memory"));
        assertThat(memory).isNotNull();
        return Long.parseLong(memory.getProperty("used_memory"));
    }

    private String getRedisConfig(String key) {
        Properties config = redis.execute((RedisCallback<Properties>) connection ->
                connection.serverCommands().getConfig(key));
        assertThat(config).isNotNull();
        return config.getProperty(key);
    }

    private void setRedisConfig(String key, String value) {
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().setConfig(key, value);
            return null;
        });
    }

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
    void laterArrivalsDoNotMoveTheInitialCardBehindThem() {
        var controlled = org.mockito.Mockito.spy(producer);
        var messenger = mock(BotMessenger.class);
        var users = mock(BotUserUpserter.class);
        var sessions = new BotSessionRegistry();
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var lang = com.tcleaner.core.BotLanguage.EN;
        when(users.resolveLanguage(userId)).thenReturn(lang);
        var commands = new ExportBotCommandHandler(controlled, messenger, i18n,
                new BotKeyboards(i18n), sessions, users, new QueueDisplayBuilder(i18n));
        org.mockito.Mockito.doAnswer(call -> {
            String id = seedQueuedExport("first");
            redis.opsForList().rightPush(queueName, "later arrival");
            return id;
        }).when(controlled).enqueue(userId, userId, "fixture", null, null, null,
                i18n.msg(lang, "bot.button.cancel_export"));
        commands.handleMessageText(userId, userId, "@fixture", BotWorkAdmission.IMMEDIATE);
        commands.startExport(userId, userId, 0, BotWorkAdmission.IMMEDIATE);
        verify(messenger).sendWithKeyboardGetId(org.mockito.ArgumentMatchers.eq(userId),
                org.mockito.ArgumentMatchers.contains(i18n.msg(lang, "bot.queue.starting")), any());
    }

    @Test
    void acceptedCancelCannotExpireWhileThePayloadRemainsQueued() throws Exception {
        String taskId = seedQueuedExport("durable_cancel");
        assertThat(producer.requestCancelIfCurrent(userId, taskId).accepted()).isTrue();
        // Simulate process loss before the second script commits the event.
        assertThat(redis.getExpire("cancel_export:" + taskId)).isEqualTo(-1L);
        assertThat(redis.opsForList().size(queueName)).isEqualTo(1L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"job:delivery-started:", "recovery:review:blocked:"})
    void expiredSendingLeaseCannotCancelAnUnconfirmedDelivery(String prefix) throws Exception {
        String taskId = seedQueuedExport("uncertain_delivery");
        String fence = prefix + taskId;
        redis.opsForValue().set(fence, taskId);
        assertThat(producer.requestCancelIfCurrent(userId, taskId).status())
                .isEqualTo(ExportJobProducer.CancelStatus.TOO_LATE);
        assertThat(redis.hasKey("cancel_export:" + taskId)).isFalse();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(taskId);
    }

    @Test
    void queuedCancellationCommitsRemovalTerminalMarkerAndEventTogether() throws Exception {
        String taskId = seedQueuedExport("atomic_cancel");
        String meta = "staging:meta:" + taskId;
        redis.opsForValue().set(meta, new ObjectMapper().writeValueAsString(Map.of(
                "payload", redis.opsForValue().get("job_json:" + taskId), "queue", queueName + "_staging")));
        redis.opsForValue().set("staging:recovery-attempts:" + taskId, "1");
        String newOwner = newTaskId("new_owner");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(userId, taskId);
        assertThat(request.accepted()).isTrue();
        redis.opsForValue().set(activeExportKey(), newOwner);

        producer.completeCancelRequest(userId, taskId, request, true);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.hasKey(meta)).isFalse();
        assertThat(redis.hasKey("staging:recovery-attempts:" + taskId)).isFalse();
        assertThat(redis.hasKey("job:completed:" + taskId)).isTrue();
        assertThat(redis.hasKey("cancel_export:" + taskId)).isFalse();
        assertThat(redis.hasKey("job_json:" + taskId)).isFalse();
        assertThat(redis.opsForList().size(queueName)).isZero();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
        var records = redis.opsForStream().range(statsStreamKey, Range.unbounded());
        assertThat(records).hasSize(1);
        Object rawEventPayload = records.get(0).getValue().get("payload");
        assertThat(rawEventPayload).isInstanceOf(String.class);
        JsonNode eventPayload = new ObjectMapper().readTree((String) rawEventPayload);
        assertThat(eventPayload.path("queue_message_ref_final").asBoolean()).isTrue();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(newOwner);
        assertThat(producer.isQueueProgressAllowed(userId, taskId, 123L, 77)).isFalse();
    }

    @Test
    void wrongTypeEventStreamLeavesQueuedTaskAndRequestForRetry() {
        String taskId = seedQueuedExport("cancel_retry");
        redis.opsForValue().set(statsStreamKey, "wrong-type");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(userId, taskId);

        producer.completeCancelRequest(userId, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isFalse();
        assertThat(redis.hasKey("job:completed:" + taskId)).isFalse();
        assertThat(redis.opsForList().range(queueName, 0, -1))
                .containsOnly("{\"task_id\":\"" + taskId + "\"}");
        assertThat(redis.opsForValue().get("cancel_export:" + taskId)).isEqualTo("1");

        redis.delete(statsStreamKey);
        producer.completeCancelRequest(userId, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
        assertThat(redis.opsForList().size(queueName)).isZero();
    }

    @Test
    void replacedDeletedProgressCardIsIdempotentAndCannotOverwriteAnotherCard() {
        String id = newTaskId("cancel_card");
        var old = new ExportJobProducer.QueueMessageRef(userId, 7);
        assertThat(producer.storeQueueMsgId(id, userId, 7)).isTrue();
        assertThat(producer.replaceRejectedQueueMessage(id, old, 17)).isTrue();
        assertThat(producer.replaceRejectedQueueMessage(id, old, 17)).isTrue();
        assertThat(producer.replaceRejectedQueueMessage(id, old, 18)).isFalse();
        assertThat(producer.storeQueueMsgId(id, userId, 7)).isFalse();
        assertThat(producer.getQueueMessageRef(id)).isEqualTo(new ExportJobProducer.QueueMessageRef(userId, 17));
    }

    @Test
    void stagingWindowIsStillActiveAndFallsThroughToWorkerFinalization() {
        String taskId = newTaskId("staging_window");
        String processingQueue = queueName + "_processing";
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set(activeExportKey(), taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, queueName);
        redis.opsForValue().set("queue_msg:" + taskId, "123:77");
        redis.opsForList().rightPush(processingQueue, payload);

        assertThat(producer.getActiveExport(userId)).isEqualTo(taskId);
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(userId, taskId);
        producer.completeCancelRequest(userId, taskId, request);

        assertThat(request.accepted()).isTrue();
        assertThat(producer.isJobCancelled(taskId)).isFalse();
        assertThat(redis.opsForValue().get("cancel_export:" + taskId)).isEqualTo("1");
        assertThat(redis.opsForList().size(processingQueue)).isEqualTo(1L);
    }

    @Test
    void stagingCancellationWithoutMessageRefIsIngestedAndAcknowledgedOnceOnRealRedis() throws Exception {
        String taskId = newTaskId("staging_cancel_without_ref");
        String processingQueue = queueName + "_processing";
        String newOwner = newTaskId("new_owner");
        String streamGroup = "cancel-integration-" + namespace;
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set(activeExportKey(), taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, queueName);
        redis.opsForValue().set("job:processing:" + taskId, "processing");
        redis.opsForList().rightPush(processingQueue, payload);
        redis.opsForSet().add("staging:jobs", taskId);
        redis.opsForValue().set("staging:meta:" + taskId,
                "{\"queue\":\"" + processingQueue + "\",\"payload\":\""
                        + payload.replace("\"", "\\\"") + "\"}");
        String refStateKey = "queue_msg_ref_state:" + taskId;
        redis.opsForValue().set(refStateKey, "pending", Duration.ofDays(7));

        ExportJobProducer.CancelRequestResult cancel = producer.requestCancelIfCurrent(userId, taskId);
        assertThat(cancel.accepted()).isTrue();
        redis.opsForValue().set(activeExportKey(), newOwner);
        producer.completeCancelRequest(userId, taskId, cancel, true);
        assertThat(redis.opsForList().size(processingQueue)).isEqualTo(1L);
        assertThat(producer.getQueueMessageRef(taskId)).isNull();
        assertThat(producer.isQueueMessageRefFinal(taskId)).isFalse();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(newOwner);

        // Model the seven-day pending marker expiring before a replayed worker
        // event is consumed. The event has no finality flag in this recovery
        // path, so the bot must resolve the absent state as terminal itself.
        redis.expire(refStateKey, Duration.ofMillis(1));
        Thread.sleep(25L);
        assertThat(redis.opsForValue().get(refStateKey)).isNull();
        assertThat(producer.isQueueMessageRefFinal(taskId)).isTrue();

        StatsEventPayload workerEvent = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(taskId)
                .botUserId(userId)
                .status("cancelled")
                .source("worker")
                .build();
        redis.opsForStream().add(statsStreamKey, Map.of(
                "payload", new ObjectMapper().registerModule(new JavaTimeModule())
                        .writeValueAsString(workerEvent)));
        redis.opsForStream().createGroup(statsStreamKey, ReadOffset.from("0-0"), streamGroup);

        BotMessenger messenger = mock(BotMessenger.class);
        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(mock(MessageSource.class)), mock(BotUserUpserter.class));
        ObjectProvider<BotExportStatusNotifier> notifierProvider = mock(ObjectProvider.class);
        when(notifierProvider.getIfAvailable()).thenReturn(notifier);
        ExportEventIngestionService ingestion = mock(ExportEventIngestionService.class);
        ObjectProvider<ExportEventIngestionService> ingestionProvider = mock(ObjectProvider.class);
        when(ingestionProvider.getIfAvailable()).thenReturn(ingestion);
        AtomicInteger ingestCount = new AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            ingestCount.incrementAndGet();
            return null;
        }).when(ingestion).ingest(any(StatsEventPayload.class));
        StatsStreamProperties streamProps = new StatsStreamProperties(
                statsStreamKey, streamGroup, "java-test", 100, true);
        StatsStreamConsumer streamConsumer = new StatsStreamConsumer(
                new ObjectMapper().registerModule(new JavaTimeModule()), redis, streamProps,
                ingestionProvider, notifierProvider, mock(TaskScheduler.class));

        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(streamProps.group(), streamProps.consumer()),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(streamProps.key(), ReadOffset.lastConsumed()));
        assertThat(records).hasSize(1);

        streamConsumer.onMessage(asStringRecord(streamProps.key(), records.get(0)));

        assertThat(ingestCount.get()).isEqualTo(1);
        assertThat(redis.opsForStream().pending(streamProps.key(), streamProps.group())
                .getTotalPendingMessages()).isZero();
        List<MapRecord<String, Object, Object>> redelivered = redis.opsForStream().read(
                Consumer.from(streamProps.group(), streamProps.consumer()),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(streamProps.key(), ReadOffset.lastConsumed()));
        assertThat(redelivered).isNullOrEmpty();
        verify(ingestion, times(1)).ingest(any(StatsEventPayload.class));
        verifyNoInteractions(messenger);
    }

    private static MapRecord<String, String, String> asStringRecord(
            String stream, MapRecord<String, Object, Object> record) {
        return StreamRecords.newRecord()
                .in(stream)
                .withId(record.getId())
                .ofMap(Map.of("payload", String.valueOf(record.getValue().get("payload"))));
    }

    @Test
    void committedButLostLuaReplyIsResolvedFromDurableMarker() {
        String taskId = seedQueuedExport("cancel_lost_reply");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(userId, taskId);
        LostReplyRedisTemplate lostReplyRedis = new LostReplyRedisTemplate(factory, taskId);
        lostReplyRedis.afterPropertiesSet();
        producer = producer(lostReplyRedis, queueName, statsStreamKey);

        producer.completeCancelRequest(userId, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.opsForList().size(queueName)).isZero();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
    }

    private String seedQueuedExport(String label) {
        String taskId = newTaskId(label);
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set(activeExportKey(), taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, queueName);
        redis.opsForList().rightPush(queueName, payload);
        return taskId;
    }

    private String newTaskId(String label) {
        String taskId = "export_" + namespace + "_" + label;
        taskIds.add(taskId);
        return taskId;
    }

    private String activeExportKey() {
        return "active_export:" + userId;
    }

    @SuppressWarnings("unchecked")
    private static ExportJobProducer producer(
            StringRedisTemplate template, String queueName, String statsStreamKey) {
        ObjectProvider<StatsStreamPublisher> provider = mock(ObjectProvider.class);
        ExportJobProducer result = new ExportJobProducer(template,
                new ObjectMapper().registerModule(new JavaTimeModule()), queueName, provider,
                    mock(BotUserUpserter.class), mock(ExportAccess.class));
        ReflectionTestUtils.setField(result, "statsStreamKey", statsStreamKey);
        return result;
    }

    private static final class LostReplyRedisTemplate extends StringRedisTemplate {
        private final String taskId;
        private boolean loseReply = true;

        private LostReplyRedisTemplate(LettuceConnectionFactory factory, String taskId) {
            super(factory);
            this.taskId = taskId;
        }

        @Override
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            T result = super.execute(script, keys, args);
            if (loseReply && args.length == 5 && taskId.equals(args[0])) {
                loseReply = false;
                throw new IllegalStateException("Redis committed but response was lost");
            }
            return result;
        }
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
