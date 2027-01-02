package com.tcleaner.dashboard.service.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.bot.ExportAccess;
import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class SubscriptionQueryAssertions {
    private SubscriptionQueryAssertions() { }

    static void check(SubscriptionService service, ChatSubscriptionRepository repository, ChatRepository chats,
            BotUserUpserter botUsers, EntityManager entityManager, JdbcTemplate jdbc, ObjectMapper mapper,
            long owner, long chatId) {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        String port = System.getenv("TEC_TEST_REDIS_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank()) {
            throw new IllegalStateException("Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to a dedicated test Redis");
        }
        String queue = "tec_sub_query_" + UUID.randomUUID().toString().replace("-", "");
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, Integer.parseInt(port)));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        var beans = new DefaultListableBeanFactory();
        var producer = new ExportJobProducer(redis, mapper, queue,
                beans.getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), botUsers,
                new ExportAccess(jdbc));
        var meters = new SimpleMeterRegistry();
        var scheduler = new SubscriptionScheduler(repository, service, producer, chats, meters);
        String desired = ZonedDateTime.now(ZoneId.of("Europe/Moscow")).plusMinutes(4)
                .format(DateTimeFormatter.ofPattern("HH:mm"));
        var sub = service.create(owner, chatId, 24, desired, null);
        sub.setSinceDate(Instant.now().minusSeconds(25 * 3600));
        sub.setStatus(SubscriptionStatus.PAUSED);
        repository.saveAndFlush(sub);
        jdbc.execute("CREATE TEMP VIEW chats AS SELECT * FROM unavailable_chat_source");
        var statistics = entityManager.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
        boolean previous = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SubscriptionScheduler.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            assertThatThrownBy(() -> jdbc.queryForList("SELECT * FROM chats"))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            scheduler.runDueSubscriptions();
            assertThat(meters.counter("subscription.scheduler.errors").count()).isZero();
            assertThat(redis.opsForList().size(queue + "_subscription")).isZero();
            entityManager.clear();
            var active = repository.findById(sub.getId()).orElseThrow();
            active.setStatus(SubscriptionStatus.ACTIVE);
            repository.saveAndFlush(active);
            long queries = candidateQueryCount(statistics);
            scheduler.runDueSubscriptions();
            assertThat(candidateQueryCount(statistics)).isGreaterThan(queries);
            assertThat(meters.counter("subscription.scheduler.errors").count()).isEqualTo(1);
            assertThat(redis.opsForList().size(queue + "_subscription")).isZero();
            entityManager.clear();
            var unchanged = repository.findById(sub.getId()).orElseThrow();
            assertThat(unchanged.getLastRunAt()).isNull();
            assertThat(unchanged.isDispatchPending()).isFalse();
            jdbc.update("UPDATE chat_subscriptions SET last_run_at = ? WHERE id = ?", "invalid timestamp", sub.getId());
            entityManager.clear();
            scheduler.runDueSubscriptions();
            assertThat(meters.counter("subscription.scheduler.errors").count()).isEqualTo(2);
            assertThat(events.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("Critical error in SubscriptionScheduler"));
            assertThat(redis.opsForList().size(queue + "_subscription")).isZero();
        } finally {
            logger.detachAppender(events);
            events.stop();
            statistics.setStatisticsEnabled(previous);
            jdbc.execute("DROP VIEW IF EXISTS temp.chats");
            redis.delete(List.of(queue, queue + "_express", queue + "_subscription",
                    queue + "_subscription_processing"));
            factory.destroy();
        }
    }
    private static long candidateQueryCount(org.hibernate.stat.Statistics statistics) {
        return java.util.Arrays.stream(statistics.getQueries())
                .filter(query -> query.contains("s.dispatchPending = true"))
                .mapToLong(query -> statistics.getQueryStatistics(query).getExecutionCount()).sum();
    }
}
