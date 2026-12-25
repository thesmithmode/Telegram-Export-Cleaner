package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.service.stats.PeriodResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OwnerUsersLegacyTest {
    @Test
    void periodFilterPreservesLifetimeAccessOnThePreGodModeSchema(@TempDir Path directory) {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("legacy.db"));
        var scripts = new ResourceDatabasePopulator();
        for (String migration : List.of("recap-passes", "recap-admin", "recap-quota", "recap-recurring", "export-premium")) {
            scripts.addScript(new ClassPathResource("db/changelog/" + migration + ".sql"));
        }
        scripts.execute(source);
        var legacy = new JdbcTemplate(source);
        legacy.execute("""
                CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY, username TEXT, display_name TEXT,
                    total_exports INTEGER, total_messages INTEGER, total_bytes INTEGER, last_seen TEXT)
                """);
        legacy.execute("""
                CREATE TABLE export_events(bot_user_id INTEGER, started_at TEXT, messages_count INTEGER, bytes_count INTEGER)
                """);
        legacy.update("INSERT INTO export_premium(owner,actor) VALUES(42,'test')");
        legacy.update("INSERT INTO bot_users VALUES(42,'legacy','Legacy',3,35,350,NULL)");
        legacy.update("""
                INSERT INTO export_events VALUES(42,date('now','-2 days'),5,50),
                        (42,date('now','-14 days'),10,100),(42,date('now','-60 days'),20,200)
                """);
        var controller = new OwnerUsersController(legacy, new PeriodResolver());
        var admin = DashboardTestUsers.admin();
        for (var period : List.of("day", "week", "month", "year")) {
            var page = controller.users(admin, 0, 50, "messages", "desc", period, "@legacy", null, null);
            assertThat(page.content()).hasSize(1);
            var row = page.content().getFirst();
            assertThat(row.status()).isEqualTo("history");
            assertThat(row.lifetimeHistory()).isTrue();
            assertThat(row.totalMessages()).as(period).isEqualTo(
                    java.util.Map.of("day", 0L, "week", 5L, "month", 15L, "year", 35L).get(period));
        }
        var detail = controller.detail(admin, 42);
        assertThat(detail.modernRights()).isFalse();
        assertThat(detail.historyAccess()).isTrue();
        assertThat(detail.user().totalMessages()).isEqualTo(35);
    }
}
