package com.tcleaner.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.RedisCallback;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@Testcontainers(disabledWithoutDocker = true)
class ExportJobProducerRedisIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private ExportJobProducer producer;

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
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
