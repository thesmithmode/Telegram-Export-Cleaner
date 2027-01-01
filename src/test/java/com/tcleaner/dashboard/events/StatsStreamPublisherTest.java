package com.tcleaner.dashboard.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class StatsStreamPublisherTest {
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private String key;
    private StatsStreamPublisher publisher;

    @BeforeEach
    void setUp() {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        String port = System.getenv("TEC_TEST_REDIS_PORT");
        assertThat(host).as("TEC_TEST_REDIS_HOST is required").isNotBlank();
        assertThat(port).as("TEC_TEST_REDIS_PORT is required").isNotBlank();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, Integer.parseInt(port)));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        key = "test:stats:events:" + UUID.randomUUID();
        publisher = new StatsStreamPublisher(redis, new ObjectMapper().registerModule(new JavaTimeModule()),
                new StatsStreamProperties(key, "dashboard-writer", "java-bot-1", 1000, true));
    }

    @AfterEach
    void tearDown() {
        if (redis != null && key != null) redis.delete(key);
        if (factory != null) factory.destroy();
    }

    @Test
    void publishWritesSinglePayloadField() {
        publisher.publish(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED)
                .taskId("task-1").botUserId(42L).ts(Instant.parse("2026-04-15T12:00:00Z")).build());
        var records = redis.opsForStream().range(key, Range.unbounded());
        assertThat(records).hasSize(1);
        assertThat(records.get(0).getValue()).containsOnlyKeys("payload");
        assertThat((String) records.get(0).getValue().get("payload"))
                .contains("\"type\":\"export.started\"").contains("\"task_id\":\"task-1\"");
    }

    @Test
    void emptyPayloadIsWritten() {
        publisher.publish(new StatsEventPayload());
        var records = redis.opsForStream().range(key, Range.unbounded());
        assertThat(records).hasSize(1);
        assertThat(records.get(0).getValue()).containsOnlyKeys("payload");
        assertThat((String) records.get(0).getValue().get("payload")).isEqualTo("{}");
    }

    @Test
    void redisFailureDoesNotThrow() {
        LettuceConnectionFactory brokenFactory = new LettuceConnectionFactory("localhost", 1);
        brokenFactory.afterPropertiesSet();
        brokenFactory.start();
        try {
            StringRedisTemplate brokenRedis = new StringRedisTemplate(brokenFactory);
            brokenRedis.afterPropertiesSet();
            StatsStreamPublisher brokenPublisher = new StatsStreamPublisher(brokenRedis, new ObjectMapper(),
                    new StatsStreamProperties(key, "dashboard-writer", "java-bot-1", 1000, true));
            assertThatCode(() -> brokenPublisher.publish(StatsEventPayload.builder()
                    .type(StatsEventType.EXPORT_STARTED).taskId("task-err").build())).doesNotThrowAnyException();
            assertThat(redis.hasKey(key)).isFalse();
        } finally {
            brokenFactory.destroy();
        }
    }

    @Test
    void approximateMaxlenBoundsStream() {
        for (int i = 0; i < 1300; i++) publisher.publish(new StatsEventPayload());
        assertThat(redis.opsForStream().size(key)).isBetween(1000L, 1099L);
    }
}
