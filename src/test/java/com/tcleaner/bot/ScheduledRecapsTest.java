package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledRecapsTest {
    @TempDir Path temp;
    private JdbcTemplate db;
    private AiVault vault;
    private ScheduledRecaps recaps;
    private SubscriptionService subscriptions;
    private ExportJobProducer producer;
    private final Instant run = Instant.parse("2026-03-01T04:30:00Z");
    private ChatSubscription row;
    private String task;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("schedule.db") + "?date_class=text");
        db = new JdbcTemplate(dataSource);
        db.execute("CREATE TABLE chat_subscriptions(id INTEGER PRIMARY KEY,bot_user_id INTEGER,status TEXT,last_run_at TEXT,dispatch_revoked BOOLEAN NOT NULL DEFAULT FALSE)");
        db.update("INSERT INTO chat_subscriptions(id,bot_user_id,status,last_run_at) VALUES (7,42,'ACTIVE',datetime(?,'unixepoch'))", run.getEpochSecond());
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(dataSource);
        vault = new AiVault(db, Base64.getEncoder().encodeToString(new byte[32]), "");
        subscriptions = mock(SubscriptionService.class);
        producer = new ExportJobProducer(null, null, "queue", null, null, null);
        row = ChatSubscription.builder().id(7L).botUserId(42L)
                .status(SubscriptionStatus.ACTIVE).lastRunAt(run).build();
        when(subscriptions.findOwned(42L, 7L)).thenReturn(Optional.of(row));
        recaps = new ScheduledRecaps(db, vault, subscriptions, producer);
        task = producer.subscriptionTaskId(42, 7, "2026-03-01T04:30:00");
    }

    @Test
    void inheritsDefaultBriefThenAppliesEditsOnlyForNewRuns() {
        when(subscriptions.createReviewed(42L, 1L, 24, "09:00", false, null)).thenReturn(row);
        assertThat(recaps.create(42, 1, 24, "09:00", false, null, null, null)).isSameAs(row);
        var brief = recaps.settings(42, 7).orElseThrow();
        assertThatThrownBy(() -> recaps.instruction(42, 7, brief, "Brief")).isInstanceOf(AiVault.Unavailable.class);
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() - 1);
        var claimed = recaps.claim(42, 7, task).orElseThrow();
        assertThat(claimed.revision()).isEqualTo(brief.revision());
        assertThat(recaps.instruction(42, 7, claimed, "Brief by default")).isEqualTo("Brief by default");
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        assertThatThrownBy(() -> recaps.save(42, 7, null, null, null)).isInstanceOf(IllegalStateException.class);
        var model = new AiProviders.Model("fixture", 1024, null, null);
        vault.saveProfile(42, "openai", new byte[]{1, 2}, model);
        String key = vault.connections(42).getFirst().id();
        recaps.save(42, 7, brief.revision(), key, "Extract decisions");
        var custom = recaps.settings(42, 7).orElseThrow();
        assertThat(custom.keyId()).isEqualTo(key);
        assertThatThrownBy(() -> recaps.instruction(42, 7, claimed, "Brief")).isInstanceOf(AiVault.Unavailable.class);
        row.setLastRunAt(run.plusSeconds(86400));
        db.update("UPDATE chat_subscriptions SET last_run_at=datetime(?,'unixepoch')", row.getLastRunAt().getEpochSecond());
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() + 1);
        String next = producer.subscriptionTaskId(42, 7, "2026-03-02T04:30:00");
        var nextClaim = recaps.claim(42, 7, next).orElseThrow();
        assertThat(recaps.instruction(42, 7, nextClaim, "Brief")).isEqualTo("Extract decisions");
        assertThatThrownBy(() -> recaps.disable(42, 7, brief.revision())).isInstanceOf(IllegalStateException.class);
        recaps.disable(42, 7, custom.revision());
        assertThat(recaps.settings(42, 7)).isEmpty();
    }

    @Test
    void editingAnExistingInstructionAfterDispatchDoesNotApplyItRetroactively() {
        assertThat(recaps.fileOnly(42, 7, task)).isTrue();
        recaps.save(42, 7, null, null, "Old prompt");
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() - 1);
        assertThat(recaps.fileOnly(42, 7, task)).isFalse();
        recaps.save(42, 7, recaps.settings(42, 7).orElseThrow().revision(), null, "New prompt");
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() + 1);
        assertThat(recaps.fileOnly(42, 7, task)).isTrue();
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        db.update("UPDATE ai_schedules SET last_task=?", task);
        assertThat(recaps.fileOnly(42, 7, task)).isFalse();
    }

    @Test
    void configuringAiAfterDispatchKeepsOnlyTheCurrentFile() {
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"),
                new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(db.getDataSource());
        var store = new ScheduledResultStore(db);
        var service = new ScheduledRecapService(store, recaps, vault);
        recaps.save(42, 7, null, null, null);
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond());
        var prepared = service.prepare(42, 7, task, "text", false);
        assertThat(prepared.status()).isEqualTo("file_only");
        assertThat(prepared.exportId()).isNull();
        assertThat(store.find(42, task)).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_exports", Integer.class)).isZero();
        recaps.save(42, 7, recaps.settings(42, 7).orElseThrow().revision(), null, "New prompt");
        assertThat(service.prepare(42, 7, task, "text", false).status()).isEqualTo("file_only");
        row.setStatus(SubscriptionStatus.PAUSED);
        assertThat(service.prepare(42, 7, task, "text", false).status()).isEqualTo("cancelled");
    }

    @Test
    void staleSnapshotCannotReplaceTheNextDispatchClaim() {
        recaps.save(42, 7, null, null, null);
        db.update("UPDATE ai_schedules SET enabled_at=?,last_task='newer'", run.getEpochSecond() - 1);
        db.update("UPDATE chat_subscriptions SET last_run_at=datetime(?,'unixepoch')", run.plusSeconds(86400).getEpochSecond());
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        assertThat(db.queryForObject("SELECT last_task FROM ai_schedules", String.class)).isEqualTo("newer");
    }

    @Test
    void stalePrePauseSnapshotCannotStartAnAiRunAfterResume() {
        recaps.save(42, 7, null, null, null);
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() - 1);
        db.update("UPDATE chat_subscriptions SET dispatch_revoked=1");
        // The first read still returns ACTIVE; the database predicate must reject the stale snapshot.
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        assertThat(db.queryForObject("SELECT last_task FROM ai_schedules", String.class)).isNull();
    }

    @Test
    void newerDispatchDuringDownloadInvalidatesTheClaimedFile() {
        recaps.save(42, 7, null, null, null);
        db.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() - 1);
        var claimed = recaps.claim(42, 7, task).orElseThrow();
        db.update("UPDATE chat_subscriptions SET last_run_at=datetime(?,'unixepoch')", run.plusSeconds(86400).getEpochSecond());
        assertThatThrownBy(() -> recaps.instruction(42, 7, claimed, "Brief")).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void rejectsUnownedArchivedPausedAndInvalidSchedules() {
        assertThatThrownBy(() -> recaps.save(43, 7, null, null, null)).isInstanceOf(java.util.NoSuchElementException.class);
        for (String invalid : java.util.List.of(" ", "z".repeat(2001), "sk-proj-" + "x".repeat(55))) {
            assertThatThrownBy(() -> recaps.save(42, 7, null, null, invalid)).isInstanceOf(AiVault.Unavailable.class);
        }
        assertThatThrownBy(() -> recaps.save(42, 7, null, "missing-key", null)).isInstanceOf(AiVault.Unavailable.class);
        var disabled = new AiVault(db, "", "");
        assertThatThrownBy(() -> new ScheduledRecaps(db, disabled, subscriptions, producer)
                .save(42, 7, null, null, null)).isInstanceOf(AiVault.Unavailable.class);
        row.setLastRunAt(null);
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        row.setLastRunAt(run);
        row.setStatus(SubscriptionStatus.PAUSED);
        assertThat(recaps.claim(42, 7, task)).isEmpty();
        row.setStatus(SubscriptionStatus.ARCHIVED);
        assertThatThrownBy(() -> recaps.save(42, 7, null, null, null))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThat(recaps.settings(42, 7)).isEmpty();
    }

    @Test
    void fileOnlyDeliveryRequiresTheCurrentActiveRunOfItsOwner() {
        assertThat(recaps.validTask(42, 7, task)).isTrue();
        assertThat(recaps.validTask(43, 7, task)).isFalse();
        assertThat(recaps.validTask(42, 7, "other")).isFalse();
        row.setLastRunAt(null);
        assertThat(recaps.validTask(42, 7, task)).isFalse();
        row.setLastRunAt(run);
        row.setStatus(SubscriptionStatus.PAUSED);
        assertThat(recaps.validTask(42, 7, task)).isFalse();
    }
}
