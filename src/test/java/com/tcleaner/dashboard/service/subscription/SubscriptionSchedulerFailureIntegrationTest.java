package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class SubscriptionSchedulerFailureIntegrationTest {
    @Autowired SubscriptionService service;
    @Autowired ChatSubscriptionRepository subscriptions;
    @Autowired BotUserRepository users;
    @Autowired ChatRepository chats;
    @Autowired ExportJobProducer producer;
    @Autowired JdbcTemplate jdbc;

    @Test
    void failedFailureRecordingIsCaughtAfterTheDispatchWasClosed() {
        Instant now = Instant.now();
        long owner = System.nanoTime();
        String chatId = "-" + owner;
        users.saveAndFlush(BotUser.builder().botUserId(owner).firstSeen(now).lastSeen(now)
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        var chat = chats.saveAndFlush(Chat.builder().canonicalChatId(chatId).chatIdRaw(chatId)
                .firstSeen(now).lastSeen(now).build());
        String desired = ZonedDateTime.now(ZoneId.of("Europe/Moscow")).plusMinutes(4)
                .format(DateTimeFormatter.ofPattern("HH:mm"));
        var sub = service.create(owner, chat.getId(), 24, desired, null);
        sub.setSinceDate(now.minusSeconds(25 * 3600));
        sub = subscriptions.saveAndFlush(sub);
        long id = sub.getId();
        jdbc.execute("CREATE TEMP TRIGGER reject_record_failure BEFORE UPDATE ON chat_subscriptions "
                + "WHEN NEW.id = " + id + " AND NEW.consecutive_failures > OLD.consecutive_failures "
                + "BEGIN SELECT RAISE(FAIL, 'failure write rejected'); END");
        try {
            var meters = new SimpleMeterRegistry();
            var scheduler = new SubscriptionScheduler(subscriptions, service, producer, chats, meters);
            assertThat(scheduler.processCandidate(sub, null, now)).isFalse();
            assertThat(meters.counter("subscription.scheduler.errors").count()).isEqualTo(2);
            var saved = subscriptions.findById(id).orElseThrow();
            assertThat(saved.getLastRunAt()).isNotNull();
            assertThat(saved.isDispatchPending()).isFalse();
            assertThat(saved.getConsecutiveFailures()).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_record_failure");
            subscriptions.deleteById(id);
            chats.deleteById(chat.getId());
            users.deleteById(owner);
        }
    }
}
