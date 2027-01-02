package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class ScheduledResultStoreTest {
    @TempDir Path temp;

    static void installSchema(javax.sql.DataSource source) {
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"),
                new ClassPathResource("db/changelog/scheduled-result-offered.sql"),
                new ClassPathResource("db/changelog/scheduled-terminal-recap.sql")).execute(source);
    }

    @Test void transitionsAndReplay() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("results.db"));
        installSchema(source);
        var store = new ScheduledResultStore(new JdbcTemplate(source));
        var created = store.create(1, "task", 2, "rev", 3, "export");
        assertThat(store.create(1, "task", 2, "rev", 3, "export")).isEqualTo(created);
        assertThatThrownBy(() -> store.create(1, "task", 2, "other", 3, "export")).isInstanceOf(IllegalStateException.class);
        for (Runnable conflict : java.util.List.<Runnable>of(
                () -> store.create(1, "task", 3, "rev", 3, "export"),
                () -> store.create(1, "task", 2, "rev", 4, "export"),
                () -> store.create(1, "task", 2, "rev", 3, "other"))) {
            assertThatThrownBy(conflict::run).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> store.ready(1, "task", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.ready(1, "task", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.ownsPendingDelivery(1, "export", "d")).isTrue();
        assertThat(store.ownsPendingDelivery(2, "export", "d")).isFalse();
        assertThat(store.find(2, "task")).isEmpty();
        assertThat(store.delivered(1, "task", "d")).isFalse();
        assertThat(store.ready(1, "task", "d")).isTrue();
        assertThat(store.ready(1, "task", "different")).isFalse();
        assertThat(store.failed(1, "task", "timeout")).isFalse();
        assertThat(store.delivered(2, "task", "d")).isFalse();
        assertThat(store.offered(1, "task", "wrong")).isFalse();
        assertThat(store.offered(1, "task", "d")).isTrue();
        assertThat(store.delivered(1, "task", "d")).isTrue();
        assertThat(store.delivered(1, "task", "other")).isFalse();
        assertThat(store.ownsPendingDelivery(1, "export", "d")).isFalse();
        assertThat(store.delivered(1, "task", "d")).isTrue();
        assertThat(store.ready(1, "task", "d")).isTrue();
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("delivered");
        store.create(1, "task2", 2, "rev", 3, "export");
        assertThat(store.retryByExport(1, "export", "retry")).isTrue();
        assertThat(store.failed(1, "task2", "timeout")).isTrue();
        assertThat(store.failed(1, "task2", "timeout")).isTrue();
        assertThat(store.failed(1, "task2", "other")).isFalse();
        assertThat(store.ready(1, "task2", "d")).isFalse();
    }

    @Test void retirementRequiresAnOldCompletedRunWithoutLiveWork() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("cleanup.db"));
        installSchema(source);
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE recap_jobs(owner INTEGER, export_id TEXT)");
        db.execute("CREATE TABLE ai_recap_recovery(owner INTEGER, export_id TEXT, unsent BLOB, expires_at INTEGER)");
        db.execute("CREATE TABLE chat_subscriptions(id INTEGER, bot_user_id INTEGER, status TEXT, last_run_at TEXT)");
        db.update("INSERT INTO chat_subscriptions VALUES (2,1,'PAUSED',datetime(100,'unixepoch'))");
        var store = new ScheduledResultStore(db);
        store.terminal(1, 2, "file", "file_only");
        store.terminal(2, 2, "file", "file_only");
        assertThat(store.retire(1, "file", 2, 101)).isFalse();
        assertThat(store.terminal(1, "file")).isPresent();
        db.update("UPDATE chat_subscriptions SET last_run_at=datetime('now')");
        assertThat(store.retire(0, "file", 2, 101)).isFalse();
        assertThat(store.retire(1, "file", 0, 101)).isFalse();
        assertThat(store.retire(1, null, 2, 101)).isFalse();
        assertThat(store.retire(1, " ", 2, 101)).isFalse();
        assertThat(store.terminal(1, "file")).isPresent();
        assertThat(store.retire(1, "file", 2, 101)).isTrue();
        assertThat(store.retire(1, "file", 2, 101)).isTrue(); // lost HTTP response
        assertThat(store.terminal(1, "file")).isEmpty();
        assertThat(store.terminal(2, "file")).isPresent();
        assertThat(store.retire(2, "file", 2, 101)).isFalse();
        db.update("UPDATE chat_subscriptions SET status='ARCHIVED',last_run_at=NULL");
        store.terminal(1, 2, "stop", "cancelled");
        assertThat(store.retire(1, "stop", 2, java.time.Instant.now().getEpochSecond())).isFalse();
        assertThat(store.retire(1, "stop", 2, 101)).isTrue();
        store.terminal(1, 3, "other", "file_only");
        assertThat(store.retire(1, "other", 2, 101)).isFalse();
        store.create(1, "task", 2, "r", 100, "export");
        store.create(1, "fail", 2, "r", 100, "fail-export");
        store.failed(1, "fail", "timeout");
        assertThat(store.retire(1, "fail", 2, 101)).isFalse();
        store.terminal(1, 2, "removed", "file_only");
        db.update("DELETE FROM chat_subscriptions");
        assertThat(store.retire(1, "removed", 2, 101)).isTrue();
        assertThat(store.retire(1, "removed", 2, 101)).isTrue();
        assertThat(store.terminal(1, "removed")).isEmpty();
        assertThat(store.retire(1, "fail", 2, 101)).isFalse();
        db.update("UPDATE scheduled_results SET created_at=100");
        assertThat(store.retire(1, "task", 2, 101)).isFalse();
        store.ready(1, "task", "d");
        assertThat(store.retire(1, "task", 2, 101)).isFalse();
        store.delivered(1, "task", "d");
        db.update("INSERT INTO recap_jobs VALUES(1,'export')");
        assertThat(store.retire(1, "task", 2, 101)).isFalse();
        db.update("DELETE FROM recap_jobs");
        db.update("INSERT INTO ai_recap_recovery VALUES(1,'export',NULL,unixepoch()+60)");
        assertThat(store.retire(1, "task", 2, 101)).isFalse();
        db.update("UPDATE ai_recap_recovery SET expires_at=1,unsent=x'01'");
        assertThat(store.retire(1, "task", 2, 101)).isFalse();
        db.update("DELETE FROM ai_recap_recovery");
        assertThat(store.retire(1, "task", 2, 101)).isTrue();
        assertThat(store.retire(1, "fail", 2, 101)).isTrue();
        assertThat(store.find(1, "task")).isEmpty();
        assertThat(store.find(1, "fail")).isEmpty();
    }

    @Test void orphanExpiresOnlyWithoutJobOrCheckpoint() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("orphan.db"));
        installSchema(source);
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE recap_jobs(owner INTEGER, export_id TEXT)");
        db.execute("CREATE TABLE ai_recap_recovery(owner INTEGER, export_id TEXT, unsent BLOB, expires_at INTEGER)");
        var store = new ScheduledResultStore(db);
        store.create(1, "task", 2, "rev", 3, "export");
        assertThat(store.expireOrphan(1, "task")).isFalse();
        db.update("UPDATE scheduled_results SET created_at=unixepoch()-361");
        db.update("INSERT INTO recap_jobs VALUES(1,'export')");
        assertThat(store.expireOrphan(1, "task")).isFalse();
        db.update("DELETE FROM recap_jobs");
        db.update("INSERT INTO ai_recap_recovery VALUES(1,'export',x'01',unixepoch()+60)");
        assertThat(store.expireOrphan(1, "task")).isFalse();
        db.update("DELETE FROM ai_recap_recovery");
        assertThat(store.expireOrphan(1, "task")).isTrue();
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("failed");
    }

}
