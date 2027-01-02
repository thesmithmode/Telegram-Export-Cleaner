package com.tcleaner.dashboard.config;

import com.tcleaner.dashboard.events.StatsStreamConsumer;
import com.tcleaner.dashboard.events.StatsStreamProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Map;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import org.slf4j.LoggerFactory;
import com.tcleaner.dashboard.repository.BotUserRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@DisplayName("RedisStreamsConfig — ensureConsumerGroup")
class RedisStreamsConfigTest {

    @Autowired
    private ObjectProvider<ExportEventIngestionService> services;
    @Autowired
    private BotUserRepository users;
    private final long userId = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
    private StatsStreamProperties props;
    private RedisStreamsConfig config;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private final Logger logger = (Logger) LoggerFactory.getLogger(RedisStreamsConfig.class);
    private final Level previousLevel = logger.getLevel();
    private final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            messages.add(event.getFormattedMessage());
        }
    };
    private LettuceConnectionFactory realFactory;
    private StringRedisTemplate realRedis;
    private String key;

    @BeforeEach
    void connectRedis() {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        String port = System.getenv("TEC_TEST_REDIS_PORT");
        assertThat(host).as("TEC_TEST_REDIS_HOST is required").isNotBlank();
        assertThat(port).as("TEC_TEST_REDIS_PORT is required").isNotBlank();
        realFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, Integer.parseInt(port)));
        realFactory.afterPropertiesSet();
        realFactory.start();
        realRedis = new StringRedisTemplate(realFactory);
        realRedis.afterPropertiesSet();
        key = "test:stats:config:" + UUID.randomUUID();
        props = new StatsStreamProperties(key, "dashboard-writer", "java-bot-1", 1000L, true);
        config = new RedisStreamsConfig(realRedis, props);
    }

    @AfterEach
    void closeRedis() {
        if (config != null) config.shutdown();
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
        appender.stop();
        scheduler.destroy();
        if (realRedis != null && key != null) realRedis.delete(java.util.List.of(key, key + ":saved"));
        if (realFactory != null) realFactory.destroy();
        users.deleteById(userId);
    }

    @Nested
    @DisplayName("ensureConsumerGroup (PostConstruct)")
    class EnsureConsumerGroup {
        @Test
        void createsGroupAtBeginningOfRetainedStream() {
            realRedis.opsForStream().add(key, Map.of("payload", "{}"));
            config.ensureConsumerGroup();
            var records = realRedis.opsForStream().read(Consumer.from(props.group(), props.consumer()),
                    StreamOffset.create(key, ReadOffset.lastConsumed()));
            assertThat(records).hasSize(1);
            assertThat(records.get(0).getValue()).containsEntry("payload", "{}");
        }

        @Test
        void existingGroupIsPreserved() {
            config.ensureConsumerGroup();
            realRedis.opsForStream().add(key, Map.of("payload", "first"));
            var first = realRedis.opsForStream().read(Consumer.from(props.group(), props.consumer()),
                    StreamOffset.create(key, ReadOffset.lastConsumed()));
            assertThat(first).hasSize(1);
            config.ensureConsumerGroup();
            realRedis.opsForStream().add(key, Map.of("payload", "second"));
            var next = realRedis.opsForStream().read(Consumer.from(props.group(), props.consumer()),
                    StreamOffset.create(key, ReadOffset.lastConsumed()));
            assertThat(next).hasSize(1);
            assertThat(next.get(0).getValue()).containsEntry("payload", "second");
        }

        @Test
        void wrongKeyTypeDoesNotThrowOrReplaceValue() {
            realRedis.opsForValue().set(key, "existing");
            config.ensureConsumerGroup();
            assertThat(realRedis.opsForValue().get(key)).isEqualTo("existing");
        }
    }

    @Nested
    @DisplayName("shutdown (PreDestroy)")
    class Shutdown {

        @Test
        @DisplayName("shutdown без инициализированного container: нет NPE")
        void shutdownWithNullContainer() {
            config.shutdown();
        }
    }

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> startReader() {
        scheduler.initialize();
        assertThat(services.getObject()).isNotNull();
        var consumer = new StatsStreamConsumer(new ObjectMapper(), realRedis, props, services, scheduler);
        logger.setLevel(Level.DEBUG);
        appender.start();
        logger.addAppender(appender);
        return config.statsStreamContainer(realFactory, consumer);
    }

    private long readFailures() {
        return messages.stream().filter(line -> line.startsWith("Stats stream read failed")).count();
    }

    @Test
    void readFailureDoesNotCancelSubscriptionAndRetainedEventIsDelivered() {
        config.ensureConsumerGroup();
        publishProfile();
        realRedis.rename(key, key + ":saved");
        realRedis.opsForValue().set(key, "wrong type");
        assertReadRecovery(false);
    }

    @Test
    void missingGroupIsRecreatedBeforeReadingRetainedEvent() {
        publishProfile();
        assertReadRecovery(true);
    }

    private void publishProfile() {
        assertThat(users.existsById(userId)).isFalse();
        String payload = """
                {"type":"bot_user.seen","bot_user_id":%d,"username":"retained_user"}
                """.formatted(userId);
        realRedis.opsForStream().add(key, Map.of("payload", payload));
    }

    private void assertReadRecovery(boolean groupMissing) {
        var container = startReader();
        await().atMost(Duration.ofSeconds(5)).until(() -> readFailures() == 1);
        if (!groupMissing) realRedis.rename(key + ":saved", key);

        var executor = scheduler.getScheduledThreadPoolExecutor();
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(readFailures()).isOne();
            assertThat(executor.getQueue()).isEmpty();
            assertThat(realRedis.opsForStream().groups(key)).hasSize(groupMissing ? 0 : 1);
        });
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            assertThat(executor.getQueue()).hasSize(1);
            var groups = realRedis.opsForStream().groups(key);
            assertThat(groups).hasSize(1);
            assertThat(groups.get(0).consumerCount()).isOne();
            assertThat(users.findById(userId)).hasValueSatisfying(user ->
                    assertThat(user.getUsername()).isEqualTo("retained_user"));
            assertThat(realRedis.opsForStream().pending(key, props.group()).getTotalPendingMessages()).isZero();
        });
        assertThat(readFailures()).isOne();
        assertThat(messages.stream().filter(line -> line.contains("consumer group " + key)
                || line.contains("Consumer group " + key)).count()).isEqualTo(groupMissing ? 1 : 0);
        assertThat(container.isRunning()).isTrue();
        config.shutdown();
        assertThat(container.isRunning()).isFalse();
        assertThat(realRedis.opsForStream().read(Consumer.from(props.group(), props.consumer()),
                StreamOffset.create(key, ReadOffset.lastConsumed()))).isEmpty();
    }

    @Test
    void shutdownReleasesBackoffImmediately() throws Exception {
        config.shutdown();
        assertThat(config.awaitReadRetry()).isTrue();
        config.handleReadError(new RuntimeException("stopped"));
    }

    @Test
    void interruptedReaderPreservesInterruptFlag() {
        config.ensureConsumerGroup();
        startReader();
        try {
            Thread.currentThread().interrupt();
            config.handleReadError(new RuntimeException("connection lost"));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(readFailures()).isOne();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void shutdownDuringBackoffDoesNotRecreateGroup() {
        publishProfile();
        var container = startReader();
        await().atMost(Duration.ofSeconds(5)).until(() -> readFailures() == 1);
        config.shutdown();
        assertThat(container.isRunning()).isFalse();
        assertThat(realRedis.opsForStream().groups(key)).isEmpty();
        assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
    }
}
