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
    @Test void transitionsAndReplay() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("results.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql"), new ClassPathResource("db/changelog/scheduled-result-retry.sql"), new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(source);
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
    @Test void orphanExpiresOnlyWithoutJobOrCheckpoint() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("orphan.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql"), new ClassPathResource("db/changelog/scheduled-result-retry.sql"), new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(source);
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
