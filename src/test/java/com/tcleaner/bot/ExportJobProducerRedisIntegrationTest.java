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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExportJobProducerRedisIntegrationTest {

    private static final String REDIS_HOST = System.getenv().getOrDefault("TEC_TEST_REDIS_HOST", "localhost");
    private static final int REDIS_PORT = Integer.parseInt(
            System.getenv().getOrDefault("TEC_TEST_REDIS_PORT", "6379"));
    private static final int REDIS_DB = Integer.parseInt(
            System.getenv().getOrDefault("TEC_TEST_REDIS_DB", "15"));

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private ExportJobProducer producer;

    @BeforeEach
    void setUp() {
        RedisStandaloneConfiguration redisConfiguration = new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
        redisConfiguration.setDatabase(REDIS_DB);
        factory = new LettuceConnectionFactory(redisConfiguration);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        producer = producer(redis);
    }

    @AfterEach
    void tearDown() {
        factory.destroy();
    }

    @Test
    void queuedCancellationCommitsRemovalTerminalMarkerAndEventTogether() throws Exception {
        String taskId = seedQueuedExport("export_atomic_cancel");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(42L, taskId);
        assertThat(request.accepted()).isTrue();
        redis.opsForValue().set("active_export:42", "export_new");

        producer.completeCancelRequest(42L, taskId, request, true);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.hasKey("job:completed:" + taskId)).isTrue();
        assertThat(redis.hasKey("cancel_export:" + taskId)).isFalse();
        assertThat(redis.hasKey("job_json:" + taskId)).isFalse();
        assertThat(redis.opsForList().size("telegram_export")).isZero();
        assertThat(redis.opsForStream().size("stats:events")).isEqualTo(1L);
        var records = redis.opsForStream().range("stats:events", Range.unbounded());
        assertThat(records).hasSize(1);
        Object rawEventPayload = records.get(0).getValue().get("payload");
        assertThat(rawEventPayload).isInstanceOf(String.class);
        JsonNode eventPayload = new ObjectMapper().readTree((String) rawEventPayload);
        assertThat(eventPayload.path("queue_message_ref_final").asBoolean()).isTrue();
        assertThat(redis.opsForValue().get("active_export:42")).isEqualTo("export_new");
        assertThat(producer.isQueueProgressAllowed(42L, taskId, 123L, 77)).isFalse();
    }

    @Test
    void wrongTypeEventStreamLeavesQueuedTaskAndRequestForRetry() {
        String taskId = seedQueuedExport("export_cancel_retry");
        redis.opsForValue().set("stats:events", "wrong-type");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(42L, taskId);

        producer.completeCancelRequest(42L, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isFalse();
        assertThat(redis.hasKey("job:completed:" + taskId)).isFalse();
        assertThat(redis.opsForList().range("telegram_export", 0, -1))
                .containsOnly("{\"task_id\":\"" + taskId + "\"}");
        assertThat(redis.opsForValue().get("cancel_export:" + taskId)).isEqualTo("1");

        redis.delete("stats:events");
        producer.completeCancelRequest(42L, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.opsForStream().size("stats:events")).isEqualTo(1L);
        assertThat(redis.opsForList().size("telegram_export")).isZero();
    }

    @Test
    void stagingWindowIsStillActiveAndFallsThroughToWorkerFinalization() {
        String taskId = "export_staging_window";
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set("active_export:42", taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, "telegram_export");
        redis.opsForValue().set("queue_msg:" + taskId, "123:77");
        redis.opsForList().rightPush("telegram_export_processing", payload);

        assertThat(producer.getActiveExport(42L)).isEqualTo(taskId);
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(42L, taskId);
        producer.completeCancelRequest(42L, taskId, request);

        assertThat(request.accepted()).isTrue();
        assertThat(producer.isJobCancelled(taskId)).isFalse();
        assertThat(redis.opsForValue().get("cancel_export:" + taskId)).isEqualTo("1");
        assertThat(redis.opsForList().size("telegram_export_processing")).isEqualTo(1L);
    }

    @Test
    void stagingCancellationWithoutMessageRefIsIngestedAndAcknowledgedOnceOnRealRedis() throws Exception {
        String taskId = "export_staging_cancel_without_ref";
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set("active_export:42", taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, "telegram_export");
        redis.opsForValue().set("job:processing:" + taskId, "processing");
        redis.opsForList().rightPush("telegram_export_processing", payload);
        redis.opsForSet().add("staging:jobs", taskId);
        redis.opsForValue().set("staging:meta:" + taskId,
                "{\"queue\":\"telegram_export_processing\",\"payload\":\""
                        + payload.replace("\"", "\\\"") + "\"}");
        String refStateKey = "queue_msg_ref_state:" + taskId;
        redis.opsForValue().set(refStateKey, "pending", Duration.ofDays(7));

        ExportJobProducer.CancelRequestResult cancel = producer.requestCancelIfCurrent(42L, taskId);
        assertThat(cancel.accepted()).isTrue();
        redis.opsForValue().set("active_export:42", "export_new");
        producer.completeCancelRequest(42L, taskId, cancel, true);
        assertThat(redis.opsForList().size("telegram_export_processing")).isEqualTo(1L);
        assertThat(producer.getQueueMessageRef(taskId)).isNull();
        assertThat(producer.isQueueMessageRefFinal(taskId)).isFalse();
        assertThat(redis.opsForValue().get("active_export:42")).isEqualTo("export_new");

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
                .botUserId(42L)
                .status("cancelled")
                .source("worker")
                .build();
        redis.opsForStream().add("stats:events", Map.of(
                "payload", new ObjectMapper().registerModule(new JavaTimeModule())
                        .writeValueAsString(workerEvent)));
        redis.opsForStream().createGroup("stats:events", ReadOffset.from("0-0"), "cancel-integration");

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
                "stats:events", "cancel-integration", "java-test", 100, true);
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
        String taskId = seedQueuedExport("export_cancel_lost_reply");
        ExportJobProducer.CancelRequestResult request = producer.requestCancelIfCurrent(42L, taskId);
        LostReplyRedisTemplate lostReplyRedis = new LostReplyRedisTemplate(factory, taskId);
        lostReplyRedis.afterPropertiesSet();
        producer = producer(lostReplyRedis);

        producer.completeCancelRequest(42L, taskId, request);

        assertThat(producer.isJobCancelled(taskId)).isTrue();
        assertThat(redis.opsForList().size("telegram_export")).isZero();
        assertThat(redis.opsForStream().size("stats:events")).isEqualTo(1L);
    }

    private String seedQueuedExport(String taskId) {
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set("active_export:42", taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, "telegram_export");
        redis.opsForList().rightPush("telegram_export", payload);
        return taskId;
    }

    @SuppressWarnings("unchecked")
    private static ExportJobProducer producer(StringRedisTemplate template) {
        ObjectProvider<StatsStreamPublisher> provider = mock(ObjectProvider.class);
        return new ExportJobProducer(template,
                new ObjectMapper().registerModule(new JavaTimeModule()), "telegram_export", provider);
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
}
