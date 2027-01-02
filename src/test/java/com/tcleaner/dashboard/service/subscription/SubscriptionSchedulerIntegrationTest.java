package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class SubscriptionSchedulerIntegrationTest {
    @Autowired SubscriptionService subscriptionService;
    @Autowired ChatSubscriptionRepository subscriptionRepo;
    @Autowired BotUserRepository botUserRepo;
    @Autowired ChatRepository chatRepo;
    @Autowired EntityManager entityManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired BotUserUpserter botUsers;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private static final long BOT_USER_ID = 42L;
    private long chatRefId;

    @BeforeEach
    void seed() {
        Instant now = Instant.now();
        botUserRepo.save(BotUser.builder().botUserId(BOT_USER_ID).username("testuser")
                .displayName("Test User").firstSeen(now).lastSeen(now)
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        chatRefId = chatRepo.save(Chat.builder().canonicalChatId("-100123456789")
                .chatIdRaw("-100123456789").chatTitle("Test Chat").chatType("supergroup")
                .firstSeen(now).lastSeen(now).build()).getId();
    }

    @Test
    void schedulerClaimsAndEnqueuesTheRealSubscription() throws Exception {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        String port = System.getenv("TEC_TEST_REDIS_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank()) {
            throw new IllegalStateException("Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to a dedicated test Redis");
        }
        String queue = "tec_sub_test_" + java.util.UUID.randomUUID().toString().replace("-", "");
        var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                new org.springframework.data.redis.connection.RedisStandaloneConfiguration(host, Integer.parseInt(port)));
        factory.afterPropertiesSet();
        var redis = new org.springframework.data.redis.core.StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var producer = new com.tcleaner.bot.ExportJobProducer(redis, objectMapper, queue,
                beans.getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), botUsers,
                new com.tcleaner.bot.ExportAccess(jdbc));
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String desiredTime = java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow"))
                .plusMinutes(4).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        var chat = chatRepo.findById(chatRefId).orElseThrow();
        chat.setTopicId(317);
        chatRepo.saveAndFlush(chat);
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, desiredTime, null);
        sub.setSinceDate(Instant.now().minusSeconds(25 * 3600));
        sub.setPreserveLinks(true);
        subscriptionRepo.saveAndFlush(sub);
        String task = null;
        var statistics = entityManager.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class)
                .getStatistics();
        boolean statisticsPreviouslyEnabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            long candidateQueries = assertDeferredUntilEligible(redis, queue + "_subscription", scheduler,
                    sub.getId(), statistics);
            Instant before = Instant.now();
            scheduler.runDueSubscriptions();
            Instant after = Instant.now();
            assertThat(candidateQueryCount(statistics)).isGreaterThan(candidateQueries);
            var items = redis.opsForList().range(queue + "_subscription", 0, -1);
            assertThat(items).hasSize(1);
            var payload = objectMapper.readTree(items.getFirst());
            task = payload.path("task_id").asText();
            assertThat(task).startsWith("sub_");
            assertThat(payload.path("user_id").asLong()).isEqualTo(BOT_USER_ID);
            assertThat(payload.path("chat_id").asText()).isEqualTo("-100123456789");
            assertThat(payload.path("subscription_id").asLong()).isEqualTo(sub.getId());
            assertThat(payload.path("topic_id").asInt()).isEqualTo(317);
            assertThat(payload.path("preserve_links").asBoolean()).isTrue();
            assertThat(payload.path("from_date").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
            assertThat(payload.path("to_date").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
            var from = java.time.LocalDateTime.parse(payload.path("from_date").asText())
                    .toInstant(java.time.ZoneOffset.UTC);
            var to = java.time.LocalDateTime.parse(payload.path("to_date").asText())
                    .toInstant(java.time.ZoneOffset.UTC);
            assertThat(to).isBetween(before.minusSeconds(2), after.plusSeconds(2));
            assertThat(java.time.Duration.between(from, to)).isEqualTo(java.time.Duration.ofHours(24));
            entityManager.clear();
            var saved = subscriptionRepo.findById(sub.getId()).orElseThrow();
            assertThat(saved.getLastRunAt()).isNotNull();
            assertThat(saved.isDispatchPending()).isFalse();
            assertThat(saved.getConsecutiveFailures()).isZero();
            assertPendingDispatchReusesClaim(redis, queue + "_subscription", scheduler, saved);
            assertSuccessiveRanges(redis, queue + "_subscription", scheduler, sub.getId(), chat);
            assertExpiredPendingCases(redis, queue + "_subscription", scheduler, sub.getId());
            assertStaleCandidateCannotEnqueue(redis, queue + "_subscription", scheduler, sub.getId(), chat);
            assertPauseInvalidatesPendingSnapshot(redis, queue + "_subscription", scheduler, sub.getId(), chat);
            assertMaintenanceStopsBeforeDatabaseAndQueue(factory, queue + "_maintenance", statistics);
            assertRoundRobinFairness(redis, queue + "_fair");
            assertMissingChatDoesNotStopOtherOwners(redis, queue + "_subscription", producer, sub.getId());
            assertFailedClaimDoesNotEnqueue(redis, queue + "_subscription", scheduler, sub.getId(), chat);
        } finally {
            statistics.setStatisticsEnabled(statisticsPreviouslyEnabled);
            if (task != null) redis.delete(List.of("job_json:" + task, "job_queue:" + task,
                    "subscription:accepted:" + task));
            redis.delete(List.of(queue, queue + "_express", queue + "_subscription", queue + "_subscription_processing"));
            factory.destroy();
        }
    }


    @Test
    void emptyAndUnavailableChatQueriesAreHandled() {
        SubscriptionQueryAssertions.check(subscriptionService, subscriptionRepo, chatRepo, botUsers,
                entityManager, jdbc, objectMapper, BOT_USER_ID, chatRefId);
    }

    @Test
    void lostRedisAcknowledgementKeepsTheActualClaimPending() throws Exception {
        String host = System.getenv("TEC_TEST_REDIS_HOST");
        String port = System.getenv("TEC_TEST_REDIS_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank()) {
            throw new IllegalStateException("Set TEC_TEST_REDIS_HOST and TEC_TEST_REDIS_PORT to a dedicated test Redis");
        }
        String queue = "tec_sub_test_" + java.util.UUID.randomUUID().toString().replace("-", "");
        var directFactory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                new org.springframework.data.redis.connection.RedisStandaloneConfiguration(host, Integer.parseInt(port)));
        directFactory.afterPropertiesSet();
        var direct = new org.springframework.data.redis.core.StringRedisTemplate(directFactory);
        direct.afterPropertiesSet();
        String task = null;
        try (var proxy = new com.tcleaner.bot.RedisReplyDropProxy(host, Integer.parseInt(port),
                "subscription:accepted:sub_", true)) {
            var config = org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                    .clientOptions(io.lettuce.core.ClientOptions.builder().autoReconnect(false).build())
                    .commandTimeout(java.time.Duration.ofSeconds(3)).build();
            var proxiedFactory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(
                    new org.springframework.data.redis.connection.RedisStandaloneConfiguration("127.0.0.1", proxy.port()), config);
            proxiedFactory.setShareNativeConnection(false);
            proxiedFactory.afterPropertiesSet();
            try {
                var proxied = new org.springframework.data.redis.core.StringRedisTemplate(proxiedFactory);
                proxied.afterPropertiesSet();
                var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
                var producer = new com.tcleaner.bot.ExportJobProducer(proxied, objectMapper, queue,
                        beans.getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), botUsers,
                        new com.tcleaner.bot.ExportAccess(jdbc));
                var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
                String desired = java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow"))
                        .plusMinutes(4).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
                var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, desired, null);
                sub.setSinceDate(Instant.now().minusSeconds(25 * 3600));
                subscriptionRepo.saveAndFlush(sub);
                scheduler.runDueSubscriptions();
                assertThat(proxy.dropped()).isTrue();
                var entries = direct.opsForList().range(queue + "_subscription", 0, -1);
                assertThat(entries).hasSize(1);
                task = objectMapper.readTree(entries.getFirst()).path("task_id").asText();
                assertThat(direct.opsForValue().get("subscription:accepted:" + task)).isEqualTo("1");
                entityManager.clear();
                var pending = subscriptionRepo.findById(sub.getId()).orElseThrow();
                assertThat(pending.getLastRunAt()).isNotNull();
                assertThat(pending.isDispatchPending()).isTrue();
                assertThat(pending.getConsecutiveFailures()).isZero();
            } finally {
                proxiedFactory.destroy();
            }
        } finally {
            if (task != null) direct.delete(List.of("job_json:" + task, "job_queue:" + task,
                    "subscription:accepted:" + task));
            direct.delete(List.of(queue, queue + "_express", queue + "_subscription", queue + "_subscription_processing"));
            directFactory.destroy();
        }
    }

    private void assertMaintenanceStopsBeforeDatabaseAndQueue(
            org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory,
            String namespace, org.hibernate.stat.Statistics statistics) {
        var redis = new org.springframework.data.redis.core.StringRedisTemplate(factory);
        redis.setKeySerializer(new org.springframework.data.redis.serializer.RedisSerializer<String>() {
            @Override public byte[] serialize(String key) {
                return key == null ? null : (namespace + ":" + key).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            @Override public String deserialize(byte[] bytes) {
                return bytes == null ? null : new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                        .substring(namespace.length() + 1);
            }
        });
        redis.afterPropertiesSet();
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var producer = new com.tcleaner.bot.ExportJobProducer(redis, objectMapper, "queue",
                beans.getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), botUsers,
                new com.tcleaner.bot.ExportAccess(jdbc));
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo, metrics);
        redis.opsForValue().set("queue_subscription", "not-a-list");
        redis.opsForValue().set(com.tcleaner.bot.ExportJobProducer.MAINTENANCE_KEY, "active",
                java.time.Duration.ofSeconds(90));
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(producer::getSubscriptionQueueLength)
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            long before = statistics.getPrepareStatementCount();
            scheduler.runDueSubscriptions();
            assertThat(statistics.getPrepareStatementCount()).isEqualTo(before);
            assertThat(producer.maintenanceSeconds()).isPositive();
            assertThat(metrics.get("subscription.scheduler.errors").counter().count()).isZero();
        } finally {
            redis.delete(List.of("queue_subscription", com.tcleaner.bot.ExportJobProducer.MAINTENANCE_KEY));
        }
    }

    private void assertRoundRobinFairness(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue) throws Exception {
        Instant now = Instant.now();
        String desired = now.atZone(java.time.ZoneId.of("Europe/Moscow")).plusMinutes(4)
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var producer = new com.tcleaner.bot.ExportJobProducer(redis, objectMapper, queue,
                beans.getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), botUsers,
                new com.tcleaner.bot.ExportAccess(jdbc));
        jdbc.update("INSERT INTO export_premium(owner, actor, god_mode) VALUES (?, ?, 1)", 50L, "test");
        for (long owner : List.of(50L, 60L)) {
            botUserRepo.save(BotUser.builder().botUserId(owner).firstSeen(now).lastSeen(now)
                    .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        }
        var rows = new java.util.ArrayList<ChatSubscription>();
        var chatsById = new java.util.LinkedHashMap<Long, Chat>();
        for (int i = 0; i < 101; i++) {
            long owner = i < 100 ? 50L : 60L;
            String chatId = "-1009876" + i;
            var chat = chatRepo.save(Chat.builder().canonicalChatId(chatId).chatIdRaw(chatId)
                    .firstSeen(now).lastSeen(now).build());
            chatsById.put(chat.getId(), chat);
            rows.add(subscriptionRepo.save(ChatSubscription.builder().botUserId(owner).chatRefId(chat.getId())
                    .periodHours(24).desiredTimeMsk(desired).sinceDate(now.minusSeconds(25 * 3600))
                    .status(SubscriptionStatus.ACTIVE).build()));
        }
        subscriptionRepo.flush();
        String queueKey = queue + "_subscription";
        try {
            var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
            scheduler.processCandidates(rows, chatsById, now, 100);
            var items = redis.opsForList().range(queueKey, 0, -1);
            assertThat(items).hasSize(100);
            assertThat(objectMapper.readTree(items.get(0)).path("user_id").asLong()).isEqualTo(50L);
            assertThat(objectMapper.readTree(items.get(1)).path("user_id").asLong()).isEqualTo(60L);
            clearFairnessTasks(redis, queueKey);
            assertSingleSlotRotates(redis, queueKey, producer, rows, chatsById, now);
            clearFairnessTasks(redis, queueKey);
            SubscriptionLastSlotAssertions.check(redis, queueKey, producer, subscriptionRepo, subscriptionService,
                    chatRepo, entityManager, jdbc, objectMapper, rows, chatsById, now);
        } finally {
            clearFairnessTasks(redis, queueKey);
            redis.delete(List.of(queue, queue + "_express", queueKey, queue + "_subscription_processing"));
        }
    }

    private void assertSingleSlotRotates(org.springframework.data.redis.core.StringRedisTemplate redis, String queue,
            com.tcleaner.bot.ExportJobProducer producer, List<ChatSubscription> rows, java.util.Map<Long, Chat> chats,
            Instant now) throws Exception {
        var ids = List.of(rows.get(0).getId(), rows.get(1).getId(), rows.get(100).getId());
        entityManager.clear();
        var candidates = ids.stream().map(id -> subscriptionRepo.findById(id).orElseThrow()).toList();
        for (var row : candidates) {
            row.setLastRunAt(null);
            row.setDispatchPending(false);
            subscriptionRepo.saveAndFlush(row);
        }
        entityManager.clear();
        candidates = ids.stream().map(id -> subscriptionRepo.findById(id).orElseThrow()).toList();
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        scheduler.processCandidates(candidates, chats, now.plusSeconds(1), 1);
        entityManager.clear();
        candidates = ids.stream().map(id -> subscriptionRepo.findById(id).orElseThrow()).toList();
        scheduler.processCandidates(candidates, chats, now.plusSeconds(2), 1);
        var items = redis.opsForList().range(queue, 0, -1);
        assertThat(items).hasSize(2);
        assertThat(objectMapper.readTree(items.get(0)).path("user_id").asLong()).isEqualTo(50L);
        assertThat(objectMapper.readTree(items.get(1)).path("user_id").asLong()).isEqualTo(60L);
    }

    private void clearFairnessTasks(org.springframework.data.redis.core.StringRedisTemplate redis, String queue)
            throws Exception {
        var items = redis.opsForList().range(queue, 0, -1);
        if (items != null) for (String item : items) {
            String task = objectMapper.readTree(item).path("task_id").asText();
            redis.delete(List.of("job_json:" + task, "job_queue:" + task, "subscription:accepted:" + task));
        }
        redis.delete(queue);
    }

    private void assertMissingChatDoesNotStopOtherOwners(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, com.tcleaner.bot.ExportJobProducer producer, long firstId) throws Exception {
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        Instant now = Instant.now();
        String desired = now.atZone(java.time.ZoneId.of("Europe/Moscow")).plusMinutes(4)
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        entityManager.clear();
        var first = subscriptionRepo.findById(firstId).orElseThrow();
        first.setStatus(SubscriptionStatus.ACTIVE);
        first.setPeriodHours(24);
        first.setDesiredTimeMsk(desired);
        first.setSinceDate(now.minusSeconds(25 * 3600));
        first.setLastRunAt(now.minusSeconds(25 * 3600));
        subscriptionRepo.saveAndFlush(first);
        long otherOwner = 43L;
        botUserRepo.save(BotUser.builder().botUserId(otherOwner).firstSeen(now).lastSeen(now)
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var otherChat = chatRepo.save(Chat.builder().canonicalChatId("-100123456790")
                .chatIdRaw("-100123456790").firstSeen(now).lastSeen(now).build());
        var second = subscriptionService.create(otherOwner, otherChat.getId(), 24, desired, null);
        second.setSinceDate(now.minusSeconds(25 * 3600));
        subscriptionRepo.saveAndFlush(second);
        assertThat(scheduler.isDue(first, now)).isTrue();
        scheduler.processCandidates(List.of(first, second), java.util.Map.of(otherChat.getId(), otherChat), now, 100);
        var payload = objectMapper.readTree(redis.opsForList().rightPop(queue));
        String task = payload.path("task_id").asText();
        try {
            assertThat(payload.path("user_id").asLong()).isEqualTo(otherOwner);
            assertThat(payload.path("chat_id").asText()).isEqualTo(otherChat.getChatIdRaw());
            assertThat(payload.path("subscription_id").asLong()).isEqualTo(second.getId());
            assertThat(redis.opsForList().size(queue)).isEqualTo(2);
            entityManager.clear();
            var failed = subscriptionRepo.findById(firstId).orElseThrow();
            assertThat(failed.getConsecutiveFailures()).isEqualTo(1);
            assertThat(failed.isDispatchPending()).isFalse();
            var sent = subscriptionRepo.findById(second.getId()).orElseThrow();
            assertThat(sent.getLastRunAt()).isNotNull();
            assertThat(sent.isDispatchPending()).isFalse();
            failed.setConsecutiveFailures(0);
            subscriptionRepo.saveAndFlush(failed);
        } finally {
            redis.delete(List.of("job_json:" + task, "job_queue:" + task, "subscription:accepted:" + task));
        }
    }

    private void assertExpiredPendingCases(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long id) {
        entityManager.clear();
        assertExpiredAccessClosesPending(redis, queue, scheduler, subscriptionRepo.findById(id).orElseThrow());
        entityManager.clear();
        assertExpiredDispatchIsClosed(redis, queue, scheduler, subscriptionRepo.findById(id).orElseThrow());
    }

    private void assertFailedClaimDoesNotEnqueue(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long id, Chat chat) {
        entityManager.clear();
        var candidate = subscriptionRepo.findById(id).orElseThrow();
        candidate.setStatus(SubscriptionStatus.ACTIVE);
        candidate.setPeriodHours(24);
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        candidate.setDesiredTimeMsk(now.atZone(java.time.ZoneId.of("Europe/Moscow"))
                .plusMinutes(4).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
        Instant priorRun = now.minusSeconds(25 * 3600);
        candidate.setSinceDate(priorRun);
        candidate.setLastRunAt(priorRun);
        subscriptionRepo.saveAndFlush(candidate);
        jdbc.execute("CREATE TEMP TRIGGER reject_subscription_claim BEFORE UPDATE ON chat_subscriptions "
                + "WHEN NEW.id = " + id + " AND NEW.dispatch_pending = 1 AND OLD.dispatch_pending = 0 "
                + "BEGIN SELECT RAISE(FAIL, 'claim write failed'); END");
        try {
            assertThat(scheduler.isDue(candidate, now)).isTrue();
            assertThat(scheduler.processCandidate(candidate, chat, now)).isFalse();
            assertThat(redis.opsForList().size(queue)).isEqualTo(2);
            entityManager.clear();
            var saved = subscriptionRepo.findById(id).orElseThrow();
            assertThat(saved.getLastRunAt()).isEqualTo(priorRun);
            assertThat(saved.getConsecutiveFailures()).isZero();
            assertThat(saved.isDispatchPending()).isFalse();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_subscription_claim");
        }
    }

    private void assertStaleCandidateCannotEnqueue(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long id, Chat chat) {
        entityManager.clear();
        var current = subscriptionRepo.findById(id).orElseThrow();
        current.setDesiredTimeMsk(java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow"))
                .plusMinutes(4).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
        subscriptionRepo.saveAndFlush(current);
        entityManager.detach(current);
        var snapshot = current;
        var updated = subscriptionRepo.findById(id).orElseThrow();
        updated.setPreserveLinks(!updated.isPreserveLinks());
        subscriptionRepo.saveAndFlush(updated);
        long updatedVersion = updated.getVersion();
        assertThat(updatedVersion).isGreaterThan(snapshot.getVersion());
        assertThat(scheduler.isDue(snapshot, Instant.now())).isTrue();
        assertThat(scheduler.processCandidate(snapshot, chat, Instant.now())).isFalse();
        assertThat(redis.opsForList().size(queue)).isEqualTo(2);
        entityManager.clear();
        var unchanged = subscriptionRepo.findById(id).orElseThrow();
        assertThat(unchanged.getVersion()).isEqualTo(updatedVersion);
        assertThat(unchanged.getLastRunAt()).isEqualTo(snapshot.getLastRunAt());
        assertThat(unchanged.isDispatchPending()).isFalse();
    }

    private void assertPauseInvalidatesPendingSnapshot(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long id, Chat chat) {
        entityManager.clear();
        var current = subscriptionRepo.findById(id).orElseThrow();
        Instant claimed = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertThat(subscriptionService.claimRun(id, current.getVersion(), claimed, claimed.minusSeconds(86400))).isTrue();
        entityManager.clear();
        var snapshot = subscriptionRepo.findById(id).orElseThrow();
        entityManager.detach(snapshot);
        assertThat(snapshot.isDispatchPending()).isTrue();
        subscriptionService.pause(id);
        subscriptionRepo.flush();
        assertThat(subscriptionService.mayDispatchPending(id, snapshot.getVersion())).isFalse();
        assertThat(scheduler.processCandidate(snapshot, chat, Instant.now())).isFalse();
        assertThat(redis.opsForList().size(queue)).isEqualTo(2);
        entityManager.clear();
        var paused = subscriptionRepo.findById(id).orElseThrow();
        assertThat(paused.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(paused.getConsecutiveFailures()).isZero();
    }

    private void assertPendingDispatchReusesClaim(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, ChatSubscription saved) throws Exception {
        saved.setDesiredTimeMsk(java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow"))
                .plusHours(6).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
        saved.setPreserveLinks(false);
        subscriptionRepo.saveAndFlush(saved);
        Instant claimed = Instant.now().minus(java.time.Duration.ofMinutes(10))
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertThat(subscriptionService.claimRun(saved.getId(), saved.getVersion(), claimed, null)).isTrue();
        entityManager.clear();
        var pending = subscriptionRepo.findById(saved.getId()).orElseThrow();
        pending.setPeriodHours(48);
        pending.setPreserveLinks(true);
        subscriptionRepo.saveAndFlush(pending);
        assertThat(subscriptionService.mayDispatchPending(pending.getId(), pending.getVersion())).isTrue();
        scheduler.runDueSubscriptions();
        var items = redis.opsForList().range(queue, 0, -1);
        assertThat(items).hasSize(2);
        var payload = objectMapper.readTree(items.getLast());
        String task = payload.path("task_id").asText();
        try {
            assertThat(payload.path("user_id").asLong()).isEqualTo(BOT_USER_ID);
            assertThat(payload.path("chat_id").asText()).isEqualTo("-100123456789");
            assertThat(payload.path("subscription_id").asLong()).isEqualTo(saved.getId());
            assertThat(payload.path("preserve_links").asBoolean()).isFalse();
            assertThat(java.time.LocalDateTime.parse(payload.path("from_date").asText())
                    .toInstant(java.time.ZoneOffset.UTC)).isEqualTo(claimed.minus(java.time.Duration.ofHours(24)));
            assertThat(java.time.LocalDateTime.parse(payload.path("to_date").asText())
                    .toInstant(java.time.ZoneOffset.UTC)).isEqualTo(claimed);
            entityManager.clear();
            var closed = subscriptionRepo.findById(saved.getId()).orElseThrow();
            assertThat(closed.isDispatchPending()).isFalse();
            assertThat(closed.getConsecutiveFailures()).isZero();
        } finally {
            redis.delete(List.of("job_json:" + task, "job_queue:" + task, "subscription:accepted:" + task));
        }
    }

    private void assertSuccessiveRanges(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long id, Chat chat) throws Exception {
        int iteration = 0;
        for (int drift : new int[] { -240, 0, 1500 }) {
            Instant now = Instant.now().plusSeconds(10L * ++iteration)
                    .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            Instant previous = now.minus(java.time.Duration.ofDays(1)).minusSeconds(drift);
            entityManager.clear();
            var candidate = subscriptionRepo.findById(id).orElseThrow();
            candidate.setPeriodHours(24);
            candidate.setDesiredTimeMsk(now.atZone(java.time.ZoneId.of("Europe/Moscow")).plusMinutes(4)
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
            candidate.setLastRunAt(previous);
            candidate.setLastSuccessAt(previous.plusSeconds(5));
            candidate.setPreserveLinks(false);
            subscriptionRepo.saveAndFlush(candidate);
            assertThat(scheduler.processCandidate(candidate, chat, now)).isTrue();
            var payload = objectMapper.readTree(redis.opsForList().rightPop(queue));
            String task = payload.path("task_id").asText();
            try {
                assertThat(payload.path("user_id").asLong()).isEqualTo(BOT_USER_ID);
                assertThat(payload.path("chat_id").asText()).isEqualTo("-100123456789");
                assertThat(payload.path("subscription_id").asLong()).isEqualTo(id);
                assertThat(payload.path("preserve_links").asBoolean()).isFalse();
                assertThat(java.time.LocalDateTime.parse(payload.path("from_date").asText())
                        .toInstant(java.time.ZoneOffset.UTC)).isEqualTo(previous.plusSeconds(1));
            } finally {
                redis.delete(List.of("job_json:" + task, "job_queue:" + task, "subscription:accepted:" + task));
            }
        }
        assertThat(redis.opsForList().size(queue)).isEqualTo(2);
    }

    private void assertExpiredAccessClosesPending(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, ChatSubscription saved) {
        Instant today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        // Outside the free calendar window, but still eligible for dispatch retry.
        Instant claimed = today.minus(java.time.Duration.ofDays(6)).minusSeconds(1);
        assertThat(new com.tcleaner.bot.ExportAccess(jdbc).historyLocked(BOT_USER_ID)).isTrue();
        assertThat(subscriptionService.claimRun(saved.getId(), saved.getVersion(), claimed,
                claimed.minus(java.time.Duration.ofDays(1)))).isTrue();
        entityManager.clear();
        var pending = subscriptionRepo.findById(saved.getId()).orElseThrow();
        assertThat(subscriptionService.mayDispatchPending(pending.getId(), pending.getVersion())).isTrue();
        assertThat(scheduler.processCandidate(pending, chatRepo.findById(chatRefId).orElseThrow(), today)).isFalse();
        assertThat(redis.opsForList().size(queue)).isEqualTo(2);
        entityManager.clear();
        var closed = subscriptionRepo.findById(saved.getId()).orElseThrow();
        assertThat(closed.getLastRunAt()).isEqualTo(claimed);
        assertThat(closed.isDispatchPending()).isFalse();
        assertThat(closed.getConsecutiveFailures()).isZero();
    }

    private void assertExpiredDispatchIsClosed(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, ChatSubscription saved) {
        Instant claimed = Instant.now().minus(java.time.Duration.ofDays(8))
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertThat(subscriptionService.claimRun(saved.getId(), saved.getVersion(), claimed,
                claimed.minus(java.time.Duration.ofHours(24)))).isTrue();
        entityManager.clear();
        var pending = subscriptionRepo.findById(saved.getId()).orElseThrow();
        pending.setPeriodHours(48);
        pending.setPreserveLinks(true);
        subscriptionRepo.saveAndFlush(pending);
        assertThat(subscriptionService.mayDispatchPending(pending.getId(), pending.getVersion())).isTrue();
        scheduler.runDueSubscriptions();
        assertThat(redis.opsForList().size(queue)).isEqualTo(2);
        entityManager.clear();
        var closed = subscriptionRepo.findById(saved.getId()).orElseThrow();
        assertThat(closed.getLastRunAt()).isEqualTo(claimed);
        assertThat(closed.isDispatchPending()).isFalse();
        assertThat(closed.getConsecutiveFailures()).isZero();
    }

    private long assertDeferredUntilEligible(org.springframework.data.redis.core.StringRedisTemplate redis,
            String queue, SubscriptionScheduler scheduler, long subscriptionId, org.hibernate.stat.Statistics statistics) {
        for (int i = 0; i < 100; i++) redis.opsForList().rightPush(queue, "occupied");
        long candidateQueries = candidateQueryCount(statistics);
        scheduler.runDueSubscriptions();
        assertThat(candidateQueryCount(statistics)).isEqualTo(candidateQueries);
        assertThat(redis.opsForList().size(queue)).isEqualTo(100);
        entityManager.clear();
        var deferred = subscriptionRepo.findById(subscriptionId).orElseThrow();
        assertThat(deferred.getLastRunAt()).isNull();
        assertThat(deferred.isDispatchPending()).isFalse();
        redis.delete(queue);
        deferred.setLastSuccessAt(Instant.now().minusSeconds(5 * 3600));
        subscriptionRepo.saveAndFlush(deferred);
        scheduler.runDueSubscriptions();
        assertThat(redis.opsForList().size(queue)).isZero();
        entityManager.clear();
        deferred = subscriptionRepo.findById(subscriptionId).orElseThrow();
        assertThat(deferred.getLastRunAt()).isNull();
        assertThat(deferred.isDispatchPending()).isFalse();
        deferred.setLastSuccessAt(null);
        subscriptionRepo.saveAndFlush(deferred);
        return candidateQueries;
    }

    private static long candidateQueryCount(org.hibernate.stat.Statistics statistics) {
        return java.util.Arrays.stream(statistics.getQueries())
                .filter(query -> query.contains("s.dispatchPending = true"))
                .mapToLong(query -> statistics.getQueryStatistics(query).getExecutionCount())
                .sum();
    }

}
