package com.tcleaner.dashboard.migration;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Upgrade the actual main changelog, including every SQL include, then restart on the same WAL database. */
@EnabledIf("hasBase")
class LiquibaseDriftGateTest {
    private static final String DIRECTORY = "db/changelog";
    private static final String ROOT = DIRECTORY + "/db.changelog-root.yaml";
    private static final String BASE = System.getenv().getOrDefault("TEC_MIGRATION_BASE", "origin/main");

    @Test
    void upgradeAndRestartKeepPaidWorkAndChecksums(@TempDir Path tmp) throws Exception {
        Path before = checkout(BASE, tmp.resolve("before"));
        Path candidate = checkout("HEAD", tmp.resolve("candidate"));
        String url = "jdbc:sqlite:" + tmp.resolve("dashboard.db").toAbsolutePath()
                + "?date_class=text&journal_mode=WAL&foreign_keys=on&synchronous=FULL&busy_timeout=5000";
        applyChangelog(url, before);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("""
                INSERT INTO bot_users(bot_user_id,username,display_name,first_seen,last_seen)
                VALUES(42,'fixture','Example','2026-01-01','2026-01-03')
                """);
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES('old',42,100,100,1024,unixepoch(),73,'legacy',unixepoch()+5000,'start')
                """);
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen,stage,cost)
                VALUES(42,'old','job','file',1,0,2,'start',1024,0,0,'running',2)
                """);
        db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES('job','old',2)");
        db.update("""
                INSERT INTO chats(canonical_chat_id,chat_id_raw,chat_title,first_seen,last_seen)
                VALUES('1','1','Current','2026-01-01','2026-01-03')
                """);
        // Once main has this column the fixture itself must supply the known title timestamp.
        if (db.queryForList("SELECT 1 FROM pragma_table_info('chats') WHERE name='title_seen_at'").size() == 1) {
            db.update("UPDATE chats SET title_seen_at=last_seen WHERE canonical_chat_id='1'");
        }

        db.update("""
                INSERT INTO chat_subscriptions(id,bot_user_id,chat_ref_id,period_hours,desired_time_msk,
                    since_date,last_confirm_at,confirm_sent_at,confirm_token,created_at,updated_at)
                SELECT 17,42,id,24,'10:00','2026-01-01','2026-01-01','2026-01-31','pending',
                       '2026-01-01','2026-01-31' FROM chats WHERE canonical_chat_id='1'
                """);
        String insertSchedule = """
                INSERT INTO ai_schedules(id,owner,instruction,key_id,revision,enabled_at,last_task)
                VALUES(17,42,X'0011FF','key','rev',123,'task')
                """;
        db.update(insertSchedule);
        String schedule = """
                SELECT id,owner,hex(instruction),key_id,revision,enabled_at,last_task FROM ai_schedules WHERE id=17
                """;
        var savedSchedule = db.queryForMap(schedule);
        String indexDefinitions = """
                SELECT name,sql FROM sqlite_schema WHERE type='index' AND tbl_name='chat_subscriptions' ORDER BY name
                """;
        var indexes = db.queryForList(indexDefinitions);

        for (int start = 0; start < 2; start++) {
            applyChangelog(url, candidate);
            assertThat(db.queryForObject("""
                    SELECT "table" FROM pragma_foreign_key_list('ai_schedules')
                    WHERE "from"='id' AND "to"='id' AND on_delete='CASCADE'
                    """, String.class)).isEqualTo("chat_subscriptions");
            assertThat(db.queryForMap(schedule)).isEqualTo(savedSchedule);
            assertThat(db.queryForList(indexDefinitions)).containsAll(indexes);
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM chat_subscriptions WHERE id=17 AND bot_user_id=42 AND status='ACTIVE'
                    AND confirm_token='pending' AND confirm_sent_at='2026-01-31' AND confirm_reminder_at IS NULL AND restore_run_at IS NULL
                    """, Integer.class)).isOne();
            assertThat(db.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
            assertThat(db.queryForList("PRAGMA foreign_key_check")).isEmpty();
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM recap_orders o JOIN recap_jobs j ON j.order_id=o.id AND j.owner=o.owner
                    JOIN recap_job_allocations a ON a.job_id=j.id AND a.order_id=o.id
                    WHERE o.owner=42 AND o.charge='legacy' AND o.remaining=73 AND j.stage='running'
                    AND j.cost=2 AND a.points=2 AND a.revoked=0
                    AND j.schedule_revision IS NULL AND j.schedule_run IS NULL
                    """, Integer.class)).isOne();
            assertThat(db.queryForObject("""
                    SELECT title_seen_at FROM chats WHERE canonical_chat_id='1' AND chat_title='Current'
                    """, String.class)).isEqualTo("2026-01-03");
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM bot_users WHERE bot_user_id=42 AND username='fixture' AND display_name='Example'
                    AND profile_seen_at IS NULL AND display_name_seen_at IS NULL
                    """, Integer.class)).isOne();
        }
        // A rollback of the application keeps the additive column in place.
        applyChangelog(url, before);
        assertThat(db.queryForMap(schedule)).isEqualTo(savedSchedule);
        assertThat(db.update("DELETE FROM ai_schedules WHERE id=17")).isOne();
        assertThat(db.update(insertSchedule)).isOne();
        db.update("DELETE FROM chat_subscriptions WHERE id=17");
        assertThat(db.queryForList("SELECT id FROM chat_subscriptions WHERE id=17")).isEmpty();
        assertThat(db.queryForList("SELECT id FROM ai_schedules WHERE id=17")).isEmpty();
    }

    @Test
    void refuseDanglingScheduleReferenceEvenWithNoChildRows(@TempDir Path tmp) throws Exception {
        Path before = checkout("HEAD", tmp.resolve("before"));
        Path root = before.resolve(ROOT);
        String yaml = Files.readString(root);
        String marker = "  - changeSet:\n      id: subscription-confirm-reminder-native";
        Files.writeString(root, yaml.substring(0, yaml.indexOf(marker)));
        String url = "jdbc:sqlite:" + tmp.resolve("broken.db") + "?foreign_keys=on";
        applyChangelog(url, before);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        String parent = db.queryForObject("SELECT sql FROM sqlite_schema WHERE name='chat_subscriptions'", String.class);
        db.execute("ALTER TABLE chat_subscriptions RENAME TO chat_subscriptions_temporary");
        db.execute(parent);
        db.execute("DROP TABLE chat_subscriptions_temporary");
        assertThat(db.queryForObject("SELECT \"table\" FROM pragma_foreign_key_list('ai_schedules')",
                String.class)).isEqualTo("chat_subscriptions_temporary");

        Path candidate = checkout("HEAD", tmp.resolve("candidate"));
        assertThatThrownBy(() -> applyChangelog(url, candidate))
                .hasStackTraceContaining("Unsafe schedule schema");
        assertThat(db.queryForList("""
                SELECT 1 FROM pragma_table_info('chat_subscriptions') WHERE name='confirm_reminder_at'
                """)).isEmpty();
    }

    private static void applyChangelog(String url, Path dir) throws Exception {
        try (var conn = DriverManager.getConnection(url);
             var accessor = new DirectoryResourceAccessor(dir)) {
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(conn));
            var liquibase = new Liquibase(ROOT, accessor, database);
            liquibase.setChangeLogParameter("previousBilling", "false");
            liquibase.update(new Contexts(), new LabelExpression());
        }
    }

    // Read raw Git blobs and preserve the resource paths used in DATABASECHANGELOG.
    private static Path checkout(String ref, Path dest) throws Exception {
        String tree = ref + ":src/main/resources/" + DIRECTORY;
        String files = new String(git("ls-tree", "-r", "--name-only", tree), StandardCharsets.UTF_8);
        Path dir = Files.createDirectories(dest.resolve(DIRECTORY));
        for (String file : files.lines().toList()) {
            Path target = dir.resolve(file).normalize();
            if (!target.startsWith(dir)) throw new IllegalStateException("Invalid changelog path");
            Files.createDirectories(target.getParent());
            Files.write(target, git("show", tree + "/" + file));
        }
        return dest;
    }

    private static byte[] git(String... args) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("git"));
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] out = process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new IllegalStateException("Cannot read changelog via " + command);
        return out;
    }

    static boolean hasBase() {
        // A missing checkout in CI must fail the build, never silently skip the rehearsal.
        if ("true".equals(System.getenv("GITHUB_ACTIONS"))) return true;
        try {
            git("cat-file", "-e", BASE + ":src/main/resources/" + ROOT);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
