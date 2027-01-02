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

class StatsStreamConsumerTerminalIntegrationTest extends StatsStreamConsumerRedisTestSupport {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = StatsEventType.class,
            names = {"EXPORT_CANCELLED", "EXPORT_FAILED", "EXPORT_COMPLETED"})
    void terminalNotificationWaitsForActualQueueReferenceFinalization(StatsEventType type) throws Exception {
        redis.opsForValue().set("queue_msg_ref_state:" + taskId, "pending");
        var record = pending(Map.of("payload", terminalPayload(type, false)));
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                var live = consumerWithRealNotifier(proxyFactory);
                live.onMessage(record);
                assertThat(events.findByTaskId(taskId)).isEmpty();
                assertThat(pendingCount()).isEqualTo(1);
                var queue = scheduler.getScheduledThreadPoolExecutor().getQueue();
                assertThat(queue).hasSize(1);
                assertThat(jobs.markQueueMessageRefFinal(taskId, true)).isTrue();
                makeStale(record);
                Runnable scheduled = queue.iterator().next();
                assertThat(queue.remove(scheduled)).isTrue();
                scheduled.run();
                assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
                    assertThat(event.getTaskId()).isEqualTo(taskId);
                    assertThat(event.getStatus().name()).isEqualTo(type.name().substring("EXPORT_".length()));
                });
                assertThat(pendingCount()).isZero();
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests().stream().filter(request -> request.contains("\r\nXACK\r\n")
                        && request.contains(record.getId().getValue()))).hasSize(1);
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = StatsEventType.class,
            names = {"EXPORT_CANCELLED", "EXPORT_FAILED", "EXPORT_COMPLETED"})
    void networkFailureLeavesTerminalEventPendingUntilRetry(StatsEventType type) throws Exception {
        redis.opsForValue().set("queue_msg:" + taskId, userId + ":77");
        var record = pending(Map.of("payload", terminalPayload(type, false)));
        var persistedAtAck = new AtomicBoolean();
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), request -> {
                    if (request.contains("\r\nXACK\r\n")) {
                        persistedAtAck.set(events.findByTaskId(taskId).isPresent());
                    }
                }, (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                var live = consumerWithRealNotifier(proxyFactory);
                var logs = captureConsumerLogs();
                try {
                    live.onMessage(record);
                    assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                            .filter(message -> message.contains("Temporary Telegram failure while editing terminal status")))
                            .hasSize(1);
                } finally {
                    stopCapturingConsumerLogs(logs);
                }
                assertThat(events.findByTaskId(taskId)).isEmpty();
                assertThat(pendingCount()).isEqualTo(1);
                assertThat(proxy.requests()).noneMatch(request -> request.contains("\r\nXACK\r\n"));
                var queue = scheduler.getScheduledThreadPoolExecutor().getQueue();
                assertThat(queue).hasSize(1);
                redis.delete("queue_msg:" + taskId);
                makeStale(record);
                Runnable scheduled = queue.iterator().next();
                assertThat(queue.remove(scheduled)).isTrue();
                scheduled.run();
                assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
                    assertThat(event.getTaskId()).isEqualTo(taskId);
                    assertThat(event.getStatus().name()).isEqualTo(type.name().substring("EXPORT_".length()));
                });
                assertThat(pendingCount()).isZero();
                assertThat(persistedAtAck).isTrue();
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests().stream().filter(request -> request.contains("\r\nXACK\r\n")
                        && request.contains(record.getId().getValue()))).hasSize(1);
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void queuedCancellationWithoutFutureMessageRefIsIngestedAndAcknowledged() throws Exception {
        var record = pending(Map.of("payload", terminalPayload(StatsEventType.EXPORT_CANCELLED, true)));
        var persistedAtAck = new AtomicBoolean();
        try (var proxy = new RedisCommandProxy(System.getenv("TEC_TEST_REDIS_HOST"),
                Integer.parseInt(System.getenv("TEC_TEST_REDIS_PORT")), request -> {
                    if (request.contains("\r\nXACK\r\n")) {
                        persistedAtAck.set(events.findByTaskId(taskId).isPresent());
                    }
                }, (request, reply) -> {})) {
            var proxyFactory = proxyFactory(proxy);
            try {
                consumerWithRealNotifier(proxyFactory).onMessage(record);
                assertThat(events.findByTaskId(taskId)).get().satisfies(event -> {
                    assertThat(event.getTaskId()).isEqualTo(taskId);
                    assertThat(event.getStatus()).isEqualTo(ExportStatus.CANCELLED);
                });
                assertThat(pendingCount()).isZero();
                assertThat(persistedAtAck).isTrue();
                assertThat(scheduler.getScheduledThreadPoolExecutor().getQueue()).isEmpty();
                assertThat(proxy.failure()).isNull();
                assertThat(proxy.requests().stream().filter(request -> request.contains("\r\nXACK\r\n")
                        && request.contains(record.getId().getValue()))).hasSize(1);
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    private StatsStreamConsumer consumerWithRealNotifier(LettuceConnectionFactory proxyFactory) {
        var url = new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", 1, false);
        var telegram = new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient("test-token", url);
        var notifier = new com.tcleaner.bot.BotExportStatusNotifier(jobs,
                new com.tcleaner.bot.BotMessenger(telegram, "test-token"), i18n, upserter);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("notifier", notifier);
        var proxyRedis = new StringRedisTemplate(proxyFactory);
        proxyRedis.afterPropertiesSet();
        return new StatsStreamConsumer(new ObjectMapper().registerModule(new JavaTimeModule()), proxyRedis, props,
                ingestion, beans.getBeanProvider(com.tcleaner.bot.BotExportStatusNotifier.class), scheduler);
    }

    private String terminalPayload(StatsEventType type, boolean queueMessageRefFinal) throws Exception {
        return new ObjectMapper().registerModule(new JavaTimeModule()).writeValueAsString(
                StatsEventPayload.builder().type(type).taskId(taskId).botUserId(userId)
                        .canonicalChatId(chatId).chatIdRaw(chatId).queueMessageRefFinal(queueMessageRefFinal)
                        .ts(Instant.now()).build());
    }

}
