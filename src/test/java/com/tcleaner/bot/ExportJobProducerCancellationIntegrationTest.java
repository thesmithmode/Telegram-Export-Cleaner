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
class ExportJobProducerCancellationIntegrationTest extends ExportJobProducerRedisFixture {

    @Test
    void stagingWithoutPayloadIsCleared() {
        String task = "export_stale_staging_" + namespace;
        taskIds.add(task);
        redis.opsForValue().set(activeExportKey(), task);
        redis.opsForSet().add("staging:jobs", task);
        assertThat(producer.getActiveExport(userId)).isNull();
        assertThat(redis.hasKey(activeExportKey())).isFalse();
    }

    @Test
    void laterArrivalsDoNotMoveTheInitialCardBehindThem() throws Exception {
        var requests = new java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.add(call.request()); }
        }).build();
        var telegramUrl = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var messenger = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", telegramUrl), "synthetic");
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var lang = com.tcleaner.core.BotLanguage.EN;
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), activeExportKey(),
                () -> redis.opsForList().rightPush(queueName, "later arrival"))) {
            var proxyFactory = proxyConnectionFactory(proxy);
            try {
                var template = new StringRedisTemplate(proxyFactory);
                template.afterPropertiesSet();
                var commands = new ExportBotCommandHandler(producer(template, queueName, statsStreamKey), messenger,
                        i18n, new BotKeyboards(i18n), new BotSessionRegistry(), database.users,
                        new QueueDisplayBuilder(i18n));
                commands.handleMessageText(userId, userId, "@fixture", BotWorkAdmission.IMMEDIATE);
                requests.clear();
                commands.startExport(userId, userId, 0, BotWorkAdmission.IMMEDIATE);
                String taskId = redis.opsForValue().get(activeExportKey());
                assertThat(taskId).isNotNull();
                taskIds.add(taskId);
                assertThat(proxy.dropped()).isTrue();
                assertThat(redis.opsForList().range(queueName, 0, -1))
                        .containsExactly(redis.opsForValue().get("job_json:" + taskId), "later arrival");
                assertThat(requests).hasSize(1);
                var body = new okio.Buffer();
                requests.getFirst().body().writeTo(body);
                assertThat(new ObjectMapper().readTree(body.readUtf8()).path("text").asText())
                        .contains(i18n.msg(lang, "bot.queue.starting"));
            } finally {
                proxyFactory.destroy();
            }
        }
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

    private void emitWorkerCancellation(String taskId, String streamGroup) throws Exception {
        StatsEventPayload workerEvent = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(taskId)
                .botUserId(userId)
                .chatIdRaw("@fixture")
                .status("cancelled")
                .source("worker")
                .build();
        redis.opsForStream().add(statsStreamKey, Map.of(
                "payload", new ObjectMapper().registerModule(new JavaTimeModule())
                        .writeValueAsString(workerEvent)));
        redis.opsForStream().createGroup(statsStreamKey, ReadOffset.from("0-0"), streamGroup);
    }

    @Test
    void stagingCancellationWithoutMessageRefIsIngestedAndAcknowledgedOnceOnRealRedis() throws Exception {
        String taskId = newTaskId("staging_cancel_without_ref");
        String processingQueue = queueName + "_processing";
        String newOwner = newTaskId("new_owner");
        String streamGroup = "cancel-integration-" + namespace;
        String refStateKey = seedStagingCancellation(taskId, processingQueue);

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

        emitWorkerCancellation(taskId, streamGroup);

        AtomicInteger requests = new AtomicInteger();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { requests.incrementAndGet(); }
        }).build();
        var telegramUrl = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var messenger = new BotMessenger(new DeadlineTelegramClient(http, "synthetic", telegramUrl), "synthetic");
        var notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(new BotI18nConfig().botMessageSource()), database.users);
        var ingestion = database.ingestion();
        database.jdbc.execute("CREATE TABLE ingestion_audit (operation TEXT NOT NULL)");
        database.jdbc.execute("CREATE TRIGGER audit_export_insert AFTER INSERT ON export_events "
                + "BEGIN INSERT INTO ingestion_audit VALUES ('insert'); END");
        database.jdbc.execute("CREATE TRIGGER audit_export_update AFTER UPDATE ON export_events "
                + "BEGIN INSERT INTO ingestion_audit VALUES ('update'); END");
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("notifier", notifier);
        beans.registerSingleton("ingestion", ingestion);
        var streamProps = new StatsStreamProperties(statsStreamKey, streamGroup, "java-test", 100, true);
        var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.initialize();
        var streamConsumer = new StatsStreamConsumer(
                new ObjectMapper().registerModule(new JavaTimeModule()), redis, streamProps,
                beans.getBeanProvider(ExportEventIngestionService.class),
                beans.getBeanProvider(BotExportStatusNotifier.class), scheduler);

        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(streamProps.group(), streamProps.consumer()),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(streamProps.key(), ReadOffset.lastConsumed()));
        assertThat(records).hasSize(1);

        streamConsumer.onMessage(asStringRecord(streamProps.key(), records.get(0)));

        assertThat(database.jdbc.queryForList("SELECT operation FROM ingestion_audit", String.class))
                .containsExactly("insert");
        assertThat(database.jdbc.queryForObject("SELECT status FROM export_events WHERE task_id = ?",
                String.class, taskId)).isEqualTo("CANCELLED");
        assertThat(redis.opsForStream().pending(streamProps.key(), streamProps.group())
                .getTotalPendingMessages()).isZero();
        List<MapRecord<String, Object, Object>> redelivered = redis.opsForStream().read(
                Consumer.from(streamProps.group(), streamProps.consumer()),
                StreamReadOptions.empty().count(1),
                StreamOffset.create(streamProps.key(), ReadOffset.lastConsumed()));
        assertThat(redelivered).isNullOrEmpty();
        assertThat(requests.get()).isZero();
        scheduler.shutdown();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private String seedStagingCancellation(String taskId, String processingQueue) {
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
        return refStateKey;
    }

    @Test
    void committedButLostLuaReplyIsResolvedFromDurableMarker() throws Exception {
        String taskId = seedQueuedExport("cancel_lost_reply");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(userId, taskId);
        try (var proxy = new RedisReplyDropProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), taskId)) {
            var config = LettuceClientConfiguration.builder()
                    .clientOptions(ClientOptions.builder().autoReconnect(false).build())
                    .commandTimeout(Duration.ofSeconds(3)).build();
            var proxyFactory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration("127.0.0.1", proxy.port()), config);
            proxyFactory.setShareNativeConnection(false);
            proxyFactory.afterPropertiesSet();
            try {
                var proxiedRedis = new StringRedisTemplate(proxyFactory);
                proxiedRedis.afterPropertiesSet();
                ExportJobProducer proxiedProducer = producer(proxiedRedis, queueName, statsStreamKey);
                proxiedProducer.completeCancelRequest(userId, taskId, request);
                assertThat(proxy.dropped()).isTrue();
            } finally {
                proxyFactory.destroy();
            }
        }

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.opsForList().size(queueName)).isZero();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
    }

    @Test
    void cancellationRequestsPreserveTheQueueUntilFinalization() {
        assertThat(producer.cancelExportIfCurrent(userId, "missing")).isFalse();
        org.assertj.core.api.Assertions.assertThatCode(() -> producer.cancelExport(userId)).doesNotThrowAnyException();
        for (String suffix : List.of("", "_express")) {
            String task = newTaskId("cancel_request" + suffix);
            String payload = "{\"task_id\":\"" + task + "\"}";
            redis.opsForValue().set(activeExportKey(), task);
            redis.opsForList().rightPush(queueName + suffix, payload);
            var result = producer.requestCancelIfCurrent(userId, task);
            assertThat(result.status()).isEqualTo(ExportJobProducer.CancelStatus.REQUESTED);
            assertThat(result.accepted()).isTrue();
            assertThat(result.removedFromQueue()).isFalse();
            assertThat(redis.opsForValue().get("cancel_export:" + task)).isEqualTo("1");
            assertThat(redis.hasKey(activeExportKey())).isFalse();
            assertThat(redis.opsForList().range(queueName + suffix, 0, -1)).contains(payload);
            redis.delete(queueName + suffix);
        }
        String current = seedQueuedExport("current_owner");
        String old = newTaskId("old_owner");
        String payload = redis.opsForValue().get("job_json:" + current);
        assertThat(producer.cancelExportIfCurrent(userId, old)).isFalse();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(current);
        assertThat(redis.opsForValue().get("job_json:" + current)).isEqualTo(payload);
        assertThat(redis.opsForList().range(queueName, 0, -1)).containsExactly(payload);
        assertThat(redis.hasKey("cancel_export:" + old)).isFalse();
        assertThat(producer.cancelExportIfCurrent(userId, current)).isTrue();
        assertThat(producer.isJobCancelled(current)).isTrue();
        assertThat(redis.hasKey("cancel_export:" + current)).isFalse();
        assertThat(redis.opsForList().range(queueName, 0, -1)).isEmpty();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
        assertThat(redis.hasKey(activeExportKey())).isFalse();
    }

    @Test
    void missingPayloadDoesNotClaimQueueRemovalAndSendingRejectsCancellation() {
        String task = newTaskId("missing_payload");
        redis.opsForValue().set(activeExportKey(), task);
        var result = producer.requestCancelIfCurrent(userId, task);
        assertThat(result.accepted()).isTrue();
        assertThat(result.removedFromQueue()).isFalse();
        assertThat(redis.opsForValue().get("cancel_export:" + task)).isEqualTo("1");
        assertThat(redis.hasKey("job:completed:" + task)).isFalse();
        assertThat(redis.opsForStream().size(statsStreamKey)).isZero();
        String sending = seedQueuedExport("sending");
        String payload = redis.opsForValue().get("job_json:" + sending);
        redis.opsForValue().set("job:sending:" + sending, "1");
        var tooLate = producer.requestCancelIfCurrent(userId, sending);
        assertThat(tooLate.status()).isEqualTo(ExportJobProducer.CancelStatus.TOO_LATE);
        assertThat(tooLate.accepted()).isFalse();
        assertThat(redis.hasKey("cancel_export:" + sending)).isFalse();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(sending);
        assertThat(redis.opsForList().range(queueName, 0, -1)).containsExactly(payload);
    }

    @Test
    void pendingInitialMessageRemainsNonfinalInDurableCancellationEvent() throws Exception {
        String task = seedQueuedExport("cancel_pending_reference");
        redis.opsForValue().set("queue_msg_ref_state:" + task, "pending");
        var result = producer.requestCancelIfCurrent(userId, task);
        assertThat(result.accepted()).isTrue();
        assertThat(result.removedFromQueue()).isFalse();
        producer.completeCancelRequest(userId, task, result, true);
        assertThat(producer.isJobCancelled(task)).isTrue();
        assertThat(producer.isQueueMessageRefFinal(task)).isFalse();
        var records = redis.opsForStream().range(statsStreamKey, Range.unbounded());
        assertThat(records).hasSize(1);
        var event = new ObjectMapper().readTree(String.valueOf(records.get(0).getValue().get("payload")));
        assertThat(event.path("queue_message_ref_final").asBoolean()).isFalse();
    }

    @Test
    void cancellationUsesOnlyTheDurableStreamAndClaimedWorkWaitsForWorker() {
        var publisher = new StatsStreamPublisher(redis, new ObjectMapper().registerModule(new JavaTimeModule()),
                new StatsStreamProperties(statsStreamKey, null, null, 100, true));
        var withPublisher = producerWithPublisher(publisher);
        String task = seedQueuedExport("cancel_publisher");
        withPublisher.cancelExport(userId);
        assertThat(producer.isJobCancelled(task)).isTrue();
        assertThat(redis.opsForStream().size(statsStreamKey)).isEqualTo(1L);
        redis.delete(statsStreamKey);
        String claimed = newTaskId("cancel_claimed");
        redis.opsForValue().set(activeExportKey(), claimed);
        redis.opsForValue().set("job:processing:" + claimed, "1");
        withPublisher.cancelExport(userId);
        assertThat(redis.opsForValue().get("cancel_export:" + claimed)).isEqualTo("1");
        assertThat(redis.opsForStream().size(statsStreamKey)).isZero();
    }

    @Test
    void nullCancellationResultDoesNotAlterExistingRedisState() {
        String task = seedQueuedExport("null_cancel");
        String payload = redis.opsForValue().get("job_json:" + task);
        org.assertj.core.api.Assertions.assertThatCode(() -> producer.completeCancelRequest(userId, task, null))
                .doesNotThrowAnyException();
        assertThat(redis.opsForValue().get(activeExportKey())).isEqualTo(task);
        assertThat(redis.opsForValue().get("job_json:" + task)).isEqualTo(payload);
        assertThat(redis.opsForList().range(queueName, 0, -1)).containsExactly(payload);
        assertThat(redis.hasKey("cancel_export:" + task)).isFalse();
        assertThat(redis.opsForStream().size(statsStreamKey)).isZero();
    }

}
