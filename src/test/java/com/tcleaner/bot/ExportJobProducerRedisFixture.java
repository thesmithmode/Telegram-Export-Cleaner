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
abstract class ExportJobProducerRedisFixture {

    @TempDir
    Path temp;
    ExportJobProducerTestDatabase database;
    LettuceConnectionFactory factory;
    StringRedisTemplate redis;
    ExportJobProducer producer;
    String namespace;
    String queueName;
    String statsStreamKey;
    String originalMaxmemory;
    final Set<String> memoryFixtureKeys = new LinkedHashSet<>();
    long userId;
    final Set<String> taskIds = new LinkedHashSet<>();

    @BeforeEach
    void setUp() {
        String redisHost = System.getenv("TEC_TEST_REDIS_HOST");
        String redisPort = System.getenv("TEC_TEST_REDIS_PORT");
        if (redisHost == null || redisHost.isBlank() || redisPort == null || redisPort.isBlank()) {
            throw new IllegalStateException("Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to a dedicated test Redis");
        }

        namespace = UUID.randomUUID().toString().replace("-", "");
        queueName = "tec_test_export_" + namespace;
        statsStreamKey = "tec_test:stats:" + namespace;
        userId = Long.parseUnsignedLong(namespace.substring(0, 15), 16);
        database = new ExportJobProducerTestDatabase(temp);
        database.grantHistory(userId);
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
                ownedKeys.add("staging:recovery-attempts:" + taskId);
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
        if (database != null) {
            database.close();
        }
    }

    long usedRedisMemory() {
        Properties memory = redis.execute((RedisCallback<Properties>) connection ->
                connection.serverCommands().info("memory"));
        assertThat(memory).isNotNull();
        return Long.parseLong(memory.getProperty("used_memory"));
    }

    String getRedisConfig(String key) {
        Properties config = redis.execute((RedisCallback<Properties>) connection ->
                connection.serverCommands().getConfig(key));
        assertThat(config).isNotNull();
        return config.getProperty(key);
    }

    void setRedisConfig(String key, String value) {
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().setConfig(key, value);
            return null;
        });
    }

    static MapRecord<String, String, String> asStringRecord(
            String stream, MapRecord<String, Object, Object> record) {
        return StreamRecords.newRecord()
                .in(stream)
                .withId(record.getId())
                .ofMap(Map.of("payload", String.valueOf(record.getValue().get("payload"))));
    }

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    LettuceConnectionFactory proxyConnectionFactory(RedisReplyDropProxy proxy) {
        var config = LettuceClientConfiguration.builder()
                .clientOptions(ClientOptions.builder().autoReconnect(false).build())
                .commandTimeout(Duration.ofSeconds(3)).build();
        var result = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", proxy.port()), config);
        result.setShareNativeConnection(false);
        result.afterPropertiesSet();
        return result;
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.scheduling.annotation.EnableAsync
    static class AsyncPublisherConfiguration { }

    ExportJobProducer producerWithPublisher(StatsStreamPublisher publisher) {
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("publisher", publisher);
        var result = new ExportJobProducer(redis, new ObjectMapper().registerModule(new JavaTimeModule()), queueName,
                beans.getBeanProvider(StatsStreamPublisher.class), database.users, database.access);
        ReflectionTestUtils.setField(result, "statsStreamKey", statsStreamKey);
        return result;
    }

    String seedQueuedExport(String label) {
        String taskId = newTaskId(label);
        String payload = "{\"task_id\":\"" + taskId + "\"}";
        redis.opsForValue().set(activeExportKey(), taskId);
        redis.opsForValue().set("job_json:" + taskId, payload);
        redis.opsForValue().set("job_queue:" + taskId, queueName);
        redis.opsForList().rightPush(queueName, payload);
        return taskId;
    }

    String newTaskId(String label) {
        String taskId = "export_" + namespace + "_" + label;
        taskIds.add(taskId);
        return taskId;
    }

    String activeExportKey() {
        return "active_export:" + userId;
    }

    ExportJobProducer producer(
            StringRedisTemplate template, String queueName, String statsStreamKey) {
        ObjectProvider<StatsStreamPublisher> provider = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(StatsStreamPublisher.class);
        ExportJobProducer result = new ExportJobProducer(template,
                new ObjectMapper().registerModule(new JavaTimeModule()), queueName, provider,
                    database.users, database.access);
        ReflectionTestUtils.setField(result, "statsStreamKey", statsStreamKey);
        return result;
    }

}
