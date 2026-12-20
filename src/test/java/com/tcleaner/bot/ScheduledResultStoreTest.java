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
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql")).execute(source);
        var store = new ScheduledResultStore(new JdbcTemplate(source));
        var created = store.create(1, "task", 2, "rev", 3, "export");
        assertThat(store.create(1, "task", 2, "rev", 3, "export")).isEqualTo(created);
        assertThatThrownBy(() -> store.create(1, "task", 2, "other", 3, "export")).isInstanceOf(IllegalStateException.class);
        assertThat(store.find(2, "task")).isEmpty();
        assertThat(store.delivered(1, "task", "d")).isFalse();
        assertThat(store.ready(1, "task", "d")).isTrue();
        assertThat(store.ready(1, "task", "different")).isFalse();
        assertThat(store.failed(1, "task", "timeout")).isFalse();
        assertThat(store.delivered(2, "task", "d")).isFalse();
        assertThat(store.delivered(1, "task", "d")).isTrue();
        assertThat(store.delivered(1, "task", "d")).isTrue();
        assertThat(store.ready(1, "task", "d")).isTrue();
        assertThat(store.find(1, "task").orElseThrow().status()).isEqualTo("delivered");
        store.create(1, "task2", 2, "rev", 3, "export");
        assertThat(store.failed(1, "task2", "timeout")).isTrue();
        assertThat(store.failed(1, "task2", "timeout")).isTrue();
        assertThat(store.failed(1, "task2", "other")).isFalse();
        assertThat(store.ready(1, "task2", "d")).isFalse();
    }
}
