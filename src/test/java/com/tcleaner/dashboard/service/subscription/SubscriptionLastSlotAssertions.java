package com.tcleaner.dashboard.service.subscription;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;

final class SubscriptionLastSlotAssertions {
    private SubscriptionLastSlotAssertions() { }

    static void check(StringRedisTemplate redis, String queue, ExportJobProducer producer,
            ChatSubscriptionRepository repository, SubscriptionService service, ChatRepository chats,
            EntityManager entityManager, JdbcTemplate jdbc, ObjectMapper mapper,
            List<ChatSubscription> rows, Map<Long, Chat> chatMap, Instant now) throws Exception {
        var ids = List.of(rows.get(0).getId(), rows.get(1).getId(), rows.get(100).getId());
        entityManager.clear();
        for (Long id : ids) {
            var row = repository.findById(id).orElseThrow();
            row.setLastRunAt(null);
            row.setDispatchPending(false);
            repository.saveAndFlush(row);
        }
        entityManager.clear();
        var candidates = ids.stream().map(id -> repository.findById(id).orElseThrow()).toList();
        for (int i = 0; i < 99; i++) redis.opsForList().rightPush(queue, "backlog");
        jdbc.execute("CREATE TEMP TRIGGER reject_last_slot_finish BEFORE UPDATE ON chat_subscriptions "
                + "WHEN NEW.id = " + ids.getFirst() + " AND OLD.dispatch_pending = 1 AND NEW.dispatch_pending = 0 "
                + "BEGIN SELECT RAISE(IGNORE); END");
        String task = null;
        try {
            var scheduler = new SubscriptionScheduler(repository, service, producer, chats,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
            var availableChats = new java.util.HashMap<>(chatMap);
            availableChats.remove(candidates.getFirst().getChatRefId());
            long budget = 100 - producer.getSubscriptionQueueLength();
            assertThat(budget).isEqualTo(1);
            scheduler.processCandidates(candidates, availableChats, now.plusSeconds(3), budget);
            var entries = redis.opsForList().range(queue, 0, -1);
            assertThat(entries).hasSize(100);
            var payload = mapper.readTree(entries.getLast());
            task = payload.path("task_id").asText();
            assertThat(payload.path("subscription_id").asLong()).isEqualTo(ids.get(1));
            assertThat(payload.path("user_id").asLong()).isEqualTo(candidates.get(1).getBotUserId());
            entityManager.clear();
            var missing = repository.findById(ids.getFirst()).orElseThrow();
            assertThat(missing.isDispatchPending()).isTrue();
            assertThat(missing.getConsecutiveFailures()).isZero();
            assertThat(repository.findById(ids.get(2)).orElseThrow().getLastRunAt()).isNull();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_last_slot_finish");
            redis.delete(queue);
            if (task != null) redis.delete(List.of("job_json:" + task, "job_queue:" + task,
                    "subscription:accepted:" + task));
        }
    }
}
