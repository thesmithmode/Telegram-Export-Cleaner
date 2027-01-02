package com.tcleaner.dashboard.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisConnectionUtils;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {"spring.data.redis.host=${TEC_TEST_REDIS_HOST}",
        "spring.data.redis.port=${TEC_TEST_REDIS_PORT}"})
abstract class StatsStreamConsumerRedisTestSupport {
    @Autowired ObjectProvider<ExportEventIngestionService> ingestion;
    @Autowired BotUserRepository users;
    @Autowired ChatRepository chats;
    @Autowired ExportEventRepository events;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.tcleaner.bot.ExportJobProducer jobs;
    @Autowired com.tcleaner.bot.BotI18n i18n;
    @Autowired com.tcleaner.dashboard.service.ingestion.BotUserUpserter upserter;

    final long userId = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
    final String taskId = "stats-test-" + UUID.randomUUID();
    final String chatId = "stats-test-" + UUID.randomUUID();
    LettuceConnectionFactory factory;
    StringRedisTemplate redis;
    StreamOperations<String, String, String> stream;
    ThreadPoolTaskScheduler scheduler;
    StatsStreamProperties props;
    StatsStreamConsumer consumer;
    String trigger;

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
        stream = redis.opsForStream();
        props = new StatsStreamProperties("test:stats:consumer:" + UUID.randomUUID(), "group", "consumer", 1000, true);
        stream.add(props.key(), Map.of("bootstrap", "1"));
        stream.createGroup(props.key(), ReadOffset.latest(), props.group());
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        consumer = new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()),
                redis, props, ingestion, scheduler);
    }

    @AfterEach
    void tearDown() {
        if (trigger != null) jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
        if (scheduler != null) scheduler.destroy();
        if (redis != null && props != null) {
            redis.delete(props.key());
            redis.delete("queue_msg:" + taskId);
            redis.delete("queue_msg_ref_state:" + taskId);
        }
        if (factory != null) factory.destroy();
        events.findByTaskId(taskId).ifPresent(events::delete);
        chats.findByCanonicalChatIdAndTopicId(chatId, null).ifPresent(chats::delete);
        users.deleteById(userId);
    }

    LettuceConnectionFactory proxyFactory(RedisCommandProxy proxy) {
        var proxyFactory = new LettuceConnectionFactory("127.0.0.1", proxy.port());
        proxyFactory.afterPropertiesSet();
        proxyFactory.start();
        return proxyFactory;
    }

    StatsStreamConsumer proxyConsumer(LettuceConnectionFactory proxyFactory) {
        var proxyRedis = new StringRedisTemplate(proxyFactory);
        proxyRedis.afterPropertiesSet();
        return new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()),
                proxyRedis, props, ingestion, scheduler);
    }

    ListAppender<ILoggingEvent> captureConsumerLogs() {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(StatsStreamConsumer.class)).addAppender(appender);
        return appender;
    }

    void stopCapturingConsumerLogs(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(StatsStreamConsumer.class)).detachAppender(appender);
        appender.stop();
    }

    void makeStale(MapRecord<String, String, String> record) {
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XCLAIM",
                bytes(props.key()), bytes(props.group()), bytes("previous"), bytes("0"),
                bytes(record.getId().getValue()), bytes("IDLE"), bytes("31000")));
    }

    void withClaimDenied(java.util.function.Consumer<StatsStreamConsumer> action) {
        String username = "stats-test-" + UUID.randomUUID();
        String password = UUID.randomUUID().toString();
        redis.execute((RedisCallback<Object>) connection -> connection.execute("ACL", bytes("SETUSER"),
                bytes(username), bytes("on"), bytes(">" + password), bytes("~" + props.key()),
                bytes("+@all"), bytes("-xclaim")));
        LettuceConnectionFactory restrictedFactory = null;
        try {
            var configuration = new RedisStandaloneConfiguration(System.getenv("TEC_TEST_REDIS_HOST"),
                    Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")));
            configuration.setUsername(username);
            configuration.setPassword(RedisPassword.of(password));
            restrictedFactory = new LettuceConnectionFactory(configuration);
            restrictedFactory.afterPropertiesSet();
            restrictedFactory.start();
            var restrictedRedis = new StringRedisTemplate(restrictedFactory);
            restrictedRedis.afterPropertiesSet();
            action.accept(new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()),
                    restrictedRedis, props, ingestion, scheduler));
        } finally {
            if (restrictedFactory != null) restrictedFactory.destroy();
            redis.execute((RedisCallback<Object>) connection ->
                    connection.execute("ACL", bytes("DELUSER"), bytes(username)));
        }
    }

    MapRecord<String, String, String> pending(Map<String, String> fields) {
        stream.add(props.key(), fields);
        var records = stream.read(Consumer.from(props.group(), props.consumer()),
                StreamOffset.create(props.key(), ReadOffset.lastConsumed()));
        assertThat(records).hasSize(1);
        return records.getFirst();
    }

    long pendingCount() {
        return stream.pending(props.key(), props.group(), Range.unbounded(), 100).size();
    }

    String exportStartedPayload() throws Exception {
        return new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(
                StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED).taskId(taskId)
                        .botUserId(userId).canonicalChatId(chatId).chatIdRaw(chatId).ts(Instant.now()).build());
    }

    String profilePayload() {
        return "{\"type\":\"bot_user.seen\",\"bot_user_id\":" + userId
                + ",\"username\":\"alice\",\"display_name\":\"Alice\",\"ts\":\"" + Instant.now() + "\"}";
    }

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
