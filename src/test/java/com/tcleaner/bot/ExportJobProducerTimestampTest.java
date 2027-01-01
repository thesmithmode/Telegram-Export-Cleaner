package com.tcleaner.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ExportJobProducerTimestampTest {
    private static final String ID = UUID.randomUUID().toString().replace("-", "");
    private static final String QUEUE = "tec_timestamp_" + ID;
    private static final long USER = Long.parseUnsignedLong(ID.substring(0, 15), 16);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("telegram.queue.name", () -> QUEUE);
        registry.add("spring.data.redis.host", () -> System.getenv().getOrDefault("TEC_TEST_REDIS_HOST", "localhost"));
        registry.add("spring.data.redis.port", () -> System.getenv().getOrDefault("TEC_TEST_REDIS_PORT", "6379"));
        registry.add("dashboard.stats.stream.key", () -> QUEUE + "_stats");
    }

    @Autowired private ExportJobProducer producer;
    @Autowired private StringRedisTemplate redis;
    @Autowired private ObjectMapper mapper;

    @Test
    void interactiveAndSubscriptionPayloadsCarryEnqueueTime() throws Exception {
        List<String> ids = new ArrayList<>();
        try {
            long before = System.currentTimeMillis();
            ids.add(producer.enqueue(USER, USER, USER));
            String date = LocalDateTime.now().toString();
            ids.add(producer.enqueueSubscription(USER, USER, "@fixture", date, date, 7L));
            long after = System.currentTimeMillis();
            for (String id : ids) {
                String payload = redis.opsForValue().get("job_json:" + id);
                assertThat(payload).isNotNull();
                JsonNode timestamp = mapper.readTree(payload).path("enqueued_at_ms");
                assertThat(timestamp.isIntegralNumber()).isTrue();
                assertThat(timestamp.asLong()).isBetween(before, after);
            }
            assertThat(redis.opsForList().size(QUEUE)).isEqualTo(1L);
            assertThat(redis.opsForList().size(QUEUE + "_subscription")).isEqualTo(1L);
        } finally {
            List<String> keys = new ArrayList<>(List.of(QUEUE, QUEUE + "_express", QUEUE + "_subscription",
                    "active_export:" + USER));
            for (String id : ids) {
                keys.addAll(List.of("job_json:" + id, "job_queue:" + id,
                        "queue_msg_ref_state:" + id, "subscription:accepted:" + id));
            }
            redis.delete(keys);
        }
    }
}
