package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.web.StarsAdminController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=2")
@DirtiesContext
class GodModeTransactionTest {
    @TempDir static Path directory;

    @DynamicPropertySource
    static void sqlite(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + directory.resolve("rights.db")
                + "?date_class=text&journal_mode=WAL&busy_timeout=10000");
    }

    @Autowired JdbcTemplate db;
    @Autowired StarsAdminController admin;
    @Autowired SubscriptionService schedules;
    @Autowired ChatSubscriptionRepository repository;
    @Autowired TransactionTemplate tx;
    // Background cleanup and cron jobs must not take connections reserved for the competing transactions.
    @BeforeAll
    static void pauseBackgroundJobs(@Autowired ThreadPoolTaskScheduler scheduler) throws InterruptedException {
        var paused = new CountDownLatch(1);
        scheduler.stop(paused::countDown);
        assertThat(paused.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(scheduler.isRunning()).isFalse();
    }

    private long grant(long owner) {
        db.update("INSERT INTO bot_users(bot_user_id,first_seen,last_seen) VALUES(?,'2026','2026')", owner);
        db.update("""
                INSERT INTO chats(canonical_chat_id,chat_id_raw,chat_title,first_seen,last_seen,title_seen_at)
                VALUES(?,?,'Test','2026','2026','2026')
                """, Long.toString(owner), Long.toString(owner));
        change(owner, true);
        return db.queryForObject("SELECT id FROM chats WHERE canonical_chat_id=?", Long.class, Long.toString(owner));
    }

    private void change(long owner, boolean enabled) {
        var response = admin.godMode(DashboardTestUsers.admin(), new StarsAdminController.PremiumChange(owner, enabled));
        assertThat(response.getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void failingPauseRollsBackRevocationAndAudit() {
        long owner = 901;
        long chat = grant(owner);
        schedules.create(owner, chat, 24, "09:00", null);
        schedules.create(owner, chat, 48, "10:00", null);
        db.execute("""
                CREATE TRIGGER reject_pause BEFORE UPDATE OF status ON chat_subscriptions
                WHEN NEW.bot_user_id=901 AND NEW.status='PAUSED'
                BEGIN SELECT RAISE(ABORT, 'pause rejected'); END
                """);
        try {
            assertThatThrownBy(() -> change(owner, false)).hasStackTraceContaining("pause rejected");
            assertThat(schedules.scheduleAllowance(owner).unlimited()).isTrue();
            assertThat(schedules.activeCount(owner)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM recap_usage WHERE owner=? AND kind='god_revoke'",
                    Integer.class, owner)).isZero();
        } finally {
            db.execute("DROP TRIGGER reject_pause");
        }
    }

    @Test
    void creationRacingWithRevocationSeesTheNewLimitAndPendingDispatchIsWithdrawn() throws Exception {
        long owner = 902;
        long chat = grant(owner);
        var oldest = schedules.create(owner, chat, 24, "09:00", null);
        var next = schedules.create(owner, chat, 48, "10:00", null, true);
        db.update("UPDATE chat_subscriptions SET created_at=(SELECT created_at FROM chat_subscriptions WHERE id=?) WHERE id=?",
                oldest.getId(), next.getId());
        assertThat(schedules.claimRun(next.getId(), next.getVersion())).isTrue();
        long version = repository.findById(next.getId()).orElseThrow().getVersion();
        assertThat(schedules.mayDispatchPending(next.getId(), version)).isTrue();

        var ready = new CountDownLatch(1);
        var revoked = new CountDownLatch(1);
        var competing = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            // Acquire both connections before locking the writer. No reads on the contender yet.
            var creation = worker.submit(() -> assertThatThrownBy(() -> tx.executeWithoutResult(inner -> {
                ready.countDown();
                await(revoked);
                competing.countDown();
                schedules.create(owner, chat, 24, "11:00", null);
            })).isInstanceOf(SubscriptionService.ScheduleLimitReached.class));
            try {
                await(ready);
                tx.executeWithoutResult(outer -> {
                    change(owner, false);
                    revoked.countDown();
                    await(competing);
                });
            } finally {
                revoked.countDown();
            }
            creation.get(15, TimeUnit.SECONDS);
        }
        assertThat(schedules.mayDispatchPending(next.getId(), version)).isFalse();
        assertThat(schedules.activeCount(owner)).isOne();
        assertThat(repository.findById(oldest.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        var paused = repository.findById(next.getId()).orElseThrow();
        assertThat(paused.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(paused.isDispatchRevoked()).isTrue();
        assertThat(paused.isDispatchPending()).isFalse();
        assertThat(paused.getPeriodHours()).isEqualTo(48);
        assertThat(paused.getDesiredTimeMsk()).isEqualTo("10:00");
        assertThat(paused.isPreserveLinks()).isTrue();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
