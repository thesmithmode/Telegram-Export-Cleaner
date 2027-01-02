package com.tcleaner.dashboard.migration;

import com.tcleaner.dashboard.service.DashboardSnapshots;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.DirectoryResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

class RecapRedeployTest {
    @Test
    void existingFileOnlyResultsStaySilentAndFallbackSurvivesRestart(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        var prior = previousChangelogs(temp);
        var root = prior.resolve("db.changelog-root.yaml");
        Files.writeString(root, Files.readString(root).split("  - include:\n      file: scheduled-terminal-recap.sql")[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("INSERT INTO scheduled_terminal(owner,task,schedule_id,status) VALUES(42,'old',7,'file_only')");
        migrate(url);
        db.update("INSERT INTO scheduled_terminal(owner,task,schedule_id,status,recap_unavailable) VALUES(42,'new',7,'file_only',1)");
        migrate(url);
        assertThat(db.queryForList("SELECT recap_unavailable FROM scheduled_terminal ORDER BY task", Integer.class))
                .containsExactly(1, 0);
    }

    @Test
    void lifetimePremiumMigratesOnceWithoutPromotingNewHistoryRights(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        var prior = previousChangelogs(temp);
        var root = prior.resolve("db.changelog-root.yaml");
        Files.writeString(root, Files.readString(root).split("  - include:\n      file: god-mode.sql")[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("INSERT INTO export_premium(owner,actor) VALUES(42,'old')");
        db.update("INSERT INTO recap_free(owner,quota,remaining,expires) VALUES(42,10,7,123)");
        migrate(url);
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=42", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=42", Integer.class)).isEqualTo(7);
        db.update("INSERT INTO export_premium(owner,actor) VALUES(43,'new')");
        migrate(url);
        assertThat(db.queryForObject("SELECT count(*) FROM god_mode WHERE owner=43", Integer.class)).isZero();
    }

    @Test
    void profileUpgradeOnlySeedsKnownNamesAndDoesNotResetThemOnRestart(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        var prior = previousChangelogs(temp);
        var profile = prior.resolve("bot-user-profile.sql");
        Files.writeString(profile, Files.readString(profile).split("--changeset app:bot-user-display-name-seen")[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("""
                INSERT INTO bot_users(bot_user_id,display_name,first_seen,last_seen,profile_seen_at)
                VALUES(1,'Name','2026-01-01','2026-01-03','2026-01-02'),
                      (2,NULL,'2026-01-01','2026-01-03','2026-01-02'),
                      (3,'Legacy','2026-01-01','2026-01-03',NULL)
                """);
        db.update("""
                INSERT INTO chats(canonical_chat_id,chat_id_raw,chat_title,first_seen,last_seen)
                VALUES('1','1','Current','2026-01-01','2026-01-03'),
                      ('2','2',NULL,'2026-01-01','2026-01-03')
                """);
        migrate(url);
        String titles = "SELECT title_seen_at FROM chats ORDER BY canonical_chat_id";
        assertThat(db.queryForList(titles, String.class)).containsExactly("2026-01-03", null);
        db.update("UPDATE chats SET title_seen_at='2026-01-04' WHERE canonical_chat_id='1'");
        String timestamps = "SELECT display_name_seen_at FROM bot_users WHERE bot_user_id IN (1,2,3) ORDER BY bot_user_id";
        assertThat(db.queryForList(timestamps, String.class)).containsExactly("2026-01-02", null, null);
        db.update("UPDATE bot_users SET display_name_seen_at='2026-01-04' WHERE bot_user_id=1");
        migrate(url);
        assertThat(db.queryForList(timestamps, String.class)).containsExactly("2026-01-04", null, null);
        assertThat(db.queryForList(titles, String.class)).containsExactly("2026-01-04", null);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void enablesFreeOnceAndRespectsLaterSwitches(boolean previousBilling, @TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        var prior = previousChangelogs(temp);
        var root = prior.resolve("db.changelog-root.yaml");
        var history = Files.readString(root).split("  - changeSet:\n      id: independent-recap-sales", 2);
        assertThat(history).hasSize(2);
        Files.writeString(root, history[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("UPDATE recap_plans SET enabled=0,quota=17 WHERE id='free'");
        db.update("UPDATE recap_sales SET paused=0 WHERE id=1");
        migrate(url, Path.of("src/main/resources/db/changelog"), previousBilling);
        assertThat(db.queryForObject("SELECT quota FROM recap_plans WHERE id='free' AND enabled=1", Integer.class)).isEqualTo(17);
        assertThat(db.queryForObject("SELECT paused FROM recap_sales WHERE id=1", Integer.class)).isEqualTo(previousBilling ? 0 : 1);
        db.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        db.update("UPDATE recap_sales SET paused=0 WHERE id=1");
        migrate(url);
        assertThat(db.queryForObject("SELECT enabled FROM recap_plans WHERE id='free'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT paused FROM recap_sales WHERE id=1", Integer.class)).isZero();
    }

    @Test
    void redeployPreservesOwnerEditsUsageAndQueuedWork(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        var prior = previousChangelogs(temp);
        var quota = prior.resolve("recap-quota.sql");
        Files.writeString(quota, Files.readString(quota).split("--changeset app:recap-job-schedule")[0]);
        var recurring = prior.resolve("recap-recurring.sql");
        Files.writeString(recurring, Files.readString(recurring).split("--changeset app:recap-revoked-holds")[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("UPDATE recap_plans SET price=120,revision=revision+1 WHERE id='start'");
        db.update("INSERT INTO recap_overrides VALUES(42,'start',101)");
        db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,pre_checkout)
                VALUES('accepted',42,'start',120,100,2,'query'),('draft',42,'start',120,100,2,NULL)
                """);
        db.update("INSERT INTO recap_free VALUES(42,unixepoch()+5000,10,7)");
        db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta) VALUES(42,'summary','free',-1)");
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen)
                VALUES(42,'daily','job','file',1,0,1,'free',1024,0,0)
                """);
        db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES('hold','paid',2)");
        migrate(url);
        migrate(url);
        var restored = new JdbcTemplate(new DriverManagerDataSource(url));
        assertThat(restored.queryForList("SELECT quota_delta FROM recap_checkouts ORDER BY payload", Integer.class))
                .containsExactly(1, 0);
        assertThat(restored.queryForList("""
                EXPLAIN QUERY PLAN SELECT payload FROM recap_checkouts
                WHERE cancel_retry_at<=unixepoch() ORDER BY cancel_retry_at,payload LIMIT 5
                """)).anyMatch(row -> row.get("detail").toString().contains("recap_checkouts_retry_due"));
        assertThat(restored.queryForList("""
                EXPLAIN QUERY PLAN SELECT owner FROM recap_recurring
                WHERE cancelled=1 AND pending_plan IS NOT NULL AND expires<=unixepoch()
                ORDER BY expires,owner LIMIT 1
                """)).anyMatch(row -> row.get("detail").toString().contains("recap_recurring_invite_due"));
        assertThat(restored.queryForObject("SELECT revoked FROM recap_job_allocations WHERE job_id='hold'", Integer.class)).isZero();
        assertThat(restored.queryForObject("SELECT price FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(120);
        assertThat(restored.queryForObject("SELECT quota FROM recap_overrides WHERE owner=42", Integer.class)).isEqualTo(101);
        assertThat(restored.queryForObject("SELECT remaining FROM recap_free WHERE owner=42", Integer.class)).isEqualTo(7);
        assertThat(restored.queryForObject("SELECT delta FROM recap_usage WHERE owner=42", Integer.class)).isEqualTo(-1);
        assertThat(restored.queryForObject("""
                SELECT count(*) FROM recap_jobs WHERE owner=42 AND schedule_revision IS NULL AND schedule_run IS NULL AND followup=0
                """, Integer.class)).isOne();
        assertThat(restored.queryForObject("SELECT stage FROM recap_jobs WHERE owner=42", String.class)).isEqualTo("queued");
    }

    @Test
    void paidOrdersSurviveUpgradeLiveWalBackupAndRestore(@TempDir Path temp) throws Exception {
        Path path = temp.resolve("dashboard.db");
        var settings = new java.util.Properties();
        try (var in = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
            settings.load(in);
        }
        String url = settings.getProperty("spring.datasource.url").replace("${DASHBOARD_DB_PATH:./dashboard.db}", path.toString());
        var source = new DriverManagerDataSource(url);
        var db = new JdbcTemplate(source);
        // Apply the pre-subscription schema with its original Liquibase file names and checksums.
        var prior = previousChangelogs(temp);
        var root = prior.resolve("db.changelog-root.yaml");
        Files.writeString(root, Files.readString(root).split("  - include:\n      file: recap-quota.sql")[0]);
        var ai = prior.resolve("ai-analysis.sql");
        Files.writeString(ai, Files.readString(ai).split("--changeset tcleaner:ai-recap-effort")[0]);
        migrate(url, prior);
        // The legacy writer did not enforce foreign keys. Keep its historical event intact.
        try (var legacy = DriverManager.getConnection("jdbc:sqlite:" + path); var st = legacy.createStatement()) {
            st.execute("PRAGMA foreign_keys=OFF");
            st.executeUpdate("""
                    INSERT INTO export_events(task_id,bot_user_id,chat_ref_id,started_at,status)
                    VALUES('historic',42,17,'2026-01-01','COMPLETED')
                    """);
        }
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES('old',42,50,10,1024,unixepoch(),7,'legacy',unixepoch()+5000)
                """);
        db.update("INSERT INTO ai_recap_profiles VALUES(42,'openai','rev','gpt-4.1',28000,1024)");
        migrate(url);
        assertThat(db.queryForList("PRAGMA foreign_key_check")).isEmpty();
        assertThat(db.queryForObject("""
                SELECT c.canonical_chat_id FROM export_events e JOIN chats c ON c.id=e.chat_ref_id
                JOIN bot_users u ON u.bot_user_id=e.bot_user_id WHERE e.task_id='historic'
                """, String.class)).isEqualTo("missing-chat:17");
        assertThat(db.queryForObject("PRAGMA synchronous", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("PRAGMA foreign_keys", Integer.class)).isEqualTo(1);
        assertThat(db.queryForObject("PRAGMA journal_mode", String.class)).isEqualTo("wal");
        var backups = new DashboardSnapshots(path.toString());
        try (var writer = source.getConnection(); var st = writer.createStatement()) {
            st.execute("PRAGMA wal_autocheckpoint=0");
            st.executeUpdate("""
                    INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                    VALUES('new',43,100,100,1024,unixepoch(),86,'paid',unixepoch()+5000,'start')
                    """);
            st.executeUpdate("""
                    INSERT INTO recap_recurring(owner,plan_id,charge,expires)
                    VALUES(43,'start','paid',unixepoch()+5000)
                    """);
            st.executeUpdate("""
                    INSERT INTO recap_refund_approvals(charge,owner,price,payload,kind,actor)
                    VALUES('paid',43,100,'new','subscription','admin')
                    """);
            st.executeUpdate("""
                    INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen,
                                           schedule_revision,schedule_run,followup)
                    VALUES(43,'new','job','file',0,0,1,'start',1024,0,0,'rev',123,1)
                    """);
            st.executeUpdate("INSERT INTO export_premium(owner,granted_at,actor) VALUES(43,123,'admin')");
            st.executeUpdate("""
                    INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,pre_checkout)
                    VALUES('accepted',42,'start',120,100,2,'query'),('draft',42,'start',120,100,2,NULL)
                    """);
            st.executeUpdate("INSERT INTO recap_overrides VALUES(42,'start',101)");
            st.executeUpdate("INSERT INTO recap_job_allocations(job_id,order_id,points,revoked) VALUES('job','new',2,1)");
            st.executeUpdate("""
                    INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,full_history)
                    VALUES('temporary',43,unixepoch()+5000,10,7,'gift',1),
                          ('credits',44,unixepoch()+5000,10,6,'gift',0)
                    """);
            st.executeUpdate("INSERT INTO recap_compensation_incidents(id,starts,ends,actor,created) VALUES('outage',1,2,'admin',3)");
            st.executeUpdate("INSERT INTO recap_compensation_awards(incident_id,owner,grant_id,amount,created) VALUES('outage',44,'credits',6,3)");
            assertThat(Files.size(temp.resolve("dashboard.db-wal"))).isPositive();
            assertThat(backups.snapshot()).isTrue();
            st.executeUpdate("UPDATE ai_recap_profiles SET model_id='private-model'");
            assertThat(backups.snapshot()).isFalse();
            for (int i = 0; i < 5; i++) {
                st.executeUpdate("UPDATE recap_orders SET remaining=" + (82+i) + " WHERE charge='paid'");
                assertThat(backups.snapshot()).isTrue();
            }
        }
        Path latest;
        try (var files = Files.list(temp.resolve("finance"))) {
            var snapshots = files.sorted().toList();
            assertThat(snapshots).hasSize(4);
            latest = snapshots.getLast();
        }
        var snapshot = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + latest));
        assertThat(snapshot.queryForList("SELECT name FROM sqlite_master WHERE type='table'", String.class))
                .hasSize(20).contains("export_premium", "recap_refund_approvals", "recap_compensation_awards")
                .allMatch(name -> name.startsWith("recap_") || name.equals("export_premium"));
        String restoredUrl = "jdbc:sqlite:" + temp.resolve("restored.db");
        migrate(restoredUrl);
        var base = new JdbcTemplate(new DriverManagerDataSource(restoredUrl));
        base.update("INSERT INTO export_premium(owner,actor) VALUES(42,'old')");
        base.update("INSERT INTO ai_recap_profiles VALUES(42,'openai','rev','gpt-4.1',28000,1024,NULL)");
        try (var connection = DriverManager.getConnection(restoredUrl); var statement = connection.createStatement()) {
            statement.execute("ATTACH DATABASE '" + latest + "' AS finance");
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource("ops/restore-finance.sql"));
        }
        migrate(restoredUrl);
        var restored = new JdbcTemplate(new DriverManagerDataSource(restoredUrl));
        // Modern approvals already froze the quota before the override changed.
        String deltas = "SELECT quota_delta FROM recap_checkouts ORDER BY payload";
        assertThat(restored.queryForList(deltas, Integer.class)).containsExactly(0, 0);
        assertThat(restored.queryForObject("""
                SELECT count(*) FROM recap_jobs WHERE id='job' AND schedule_revision='rev' AND schedule_run=123 AND followup=1
                """, Integer.class)).isOne();
        assertThat(restored.queryForObject("SELECT remaining FROM recap_orders WHERE charge='legacy'", Integer.class)).isEqualTo(7);
        assertThat(restored.queryForObject("SELECT remaining FROM recap_orders JOIN recap_recurring USING(charge) WHERE charge='paid'", Integer.class)).isEqualTo(86);
        assertThat(restored.queryForObject("SELECT model_id FROM ai_recap_profiles WHERE effort IS NULL", String.class)).isEqualTo("gpt-4.1");
        assertThat(restored.queryForObject("SELECT actor FROM recap_refund_approvals WHERE charge='paid'", String.class))
                .isEqualTo("admin");
        assertThat(restored.queryForList("SELECT owner||':'||granted_at||':'||actor FROM export_premium", String.class))
                .containsExactly("43:123:admin");
        assertThat(restored.queryForList("SELECT full_history FROM recap_grants ORDER BY owner", Integer.class))
                .containsExactly(1, 0);
        assertThat(restored.queryForObject("SELECT revoked FROM recap_job_allocations", Integer.class)).isOne();
        assertThat(restored.queryForObject("SELECT amount FROM recap_compensation_awards", Integer.class)).isEqualTo(6);
        assertThat(restored.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");

        // Snapshots from before follow-up support can already contain scheduled jobs.
        snapshot.execute("ALTER TABLE recap_jobs DROP COLUMN followup");
        snapshot.update("""
                INSERT INTO recap_jobs(owner,order_id,cost,id,export_id,created,stage,question,bonus,ceiling,plan_id,bytes,period,screen)
                SELECT 44,order_id,cost,'unscheduled',export_id,created,stage,question,bonus,ceiling,plan_id,bytes,period,screen
                FROM recap_jobs WHERE id='job'
                """);
        try (var connection = DriverManager.getConnection(restoredUrl); var statement = connection.createStatement()) {
            statement.execute("ATTACH DATABASE '" + latest + "' AS finance");
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource("ops/restore-finance.sql"));
        }
        assertThat(restored.queryForObject("""
                SELECT count(*) FROM recap_jobs WHERE id='job' AND schedule_revision='rev' AND schedule_run=123 AND followup=0
                """, Integer.class)).isOne();
        assertThat(restored.queryForObject("""
                SELECT count(*) FROM recap_jobs WHERE id='unscheduled' AND schedule_revision IS NULL AND schedule_run IS NULL AND followup=0
                """, Integer.class)).isOne();

        assertThat(restored.queryForObject("SELECT god_mode FROM export_premium WHERE owner=43", Integer.class)).isZero();
        // Old snapshots predate God mode, compensation and scheduled jobs.
        snapshot.execute("ALTER TABLE export_premium DROP COLUMN god_mode");
        snapshot.execute("ALTER TABLE export_premium DROP COLUMN history_access");
        snapshot.execute("DROP TABLE recap_compensation_awards");
        snapshot.execute("DROP TABLE recap_compensation_incidents");
        snapshot.execute("ALTER TABLE recap_grants DROP COLUMN full_history");
        snapshot.execute("ALTER TABLE recap_job_allocations DROP COLUMN revoked");
        snapshot.execute("ALTER TABLE recap_jobs DROP COLUMN schedule_run");
        snapshot.execute("ALTER TABLE recap_jobs DROP COLUMN schedule_revision");
        Path normalized = temp.resolve("normalized.db");
        var normalization = new ProcessBuilder("python3", "ops/normalize-finance-snapshot.py", latest.toString(), normalized.toString())
                .inheritIO().start();
        assertThat(normalization.waitFor()).isZero();
        try (var connection = DriverManager.getConnection(restoredUrl); var statement = connection.createStatement()) {
            statement.execute("ATTACH DATABASE '" + normalized + "' AS finance");
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource("ops/restore-finance.sql"));
        }
        assertThat(restored.queryForObject("SELECT COUNT(*) FROM recap_compensation_awards", Integer.class)).isZero();
        assertThat(restored.queryForList(deltas, Integer.class)).containsExactly(1, 0);
        assertThat(restored.queryForObject("""
                SELECT count(*) FROM recap_jobs WHERE id='job' AND schedule_revision IS NULL AND schedule_run IS NULL AND followup=0
                """, Integer.class)).isOne();
        assertThat(restored.queryForObject("SELECT remaining FROM recap_orders WHERE charge='paid'", Integer.class))
                .isEqualTo(86);
        assertThat(restored.queryForList("SELECT full_history FROM recap_grants ORDER BY owner", Integer.class))
                .containsExactly(0, 0);
        assertThat(restored.queryForObject("SELECT revoked FROM recap_job_allocations", Integer.class)).isZero();
        assertThat(restored.queryForObject("SELECT god_mode FROM export_premium WHERE owner=43", Integer.class)).isOne();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void financialSnapshotYieldsToTheHostBackup(@TempDir Path temp) throws Exception {
        var dashboard = Files.createDirectory(temp.resolve("dashboard"));
        var path = dashboard.resolve("dashboard.db");
        String url = "jdbc:sqlite:" + path;
        migrate(url);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("UPDATE recap_plans SET quota=17 WHERE id='free'");
        var builder = new ProcessBuilder("bash", "ops/backup-cache.sh");
        builder.environment().put("BACKUP_LOCKFILE", temp.resolve("backup.lock").toString());
        builder.environment().put("TELEGRAM_CLEANER_BASE", temp.toString());
        builder.redirectErrorStream(true);
        builder.redirectOutput(temp.resolve("backup.log").toFile());
        try (var connection = DriverManager.getConnection(url);
             var statement = connection.createStatement()) {
            statement.execute("BEGIN EXCLUSIVE");
            var full = builder.start();
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                boolean sqliteRunning = false;
                while (full.isAlive() && System.nanoTime() < deadline) {
                    sqliteRunning = full.descendants().anyMatch(child -> child.info().command()
                            .map(command -> command.endsWith("/sqlite3")).orElse(false));
                    if (sqliteRunning) break;
                    Thread.sleep(25);
                }
                assertThat(sqliteRunning).as("host backup reached the real sqlite3 process").isTrue();
                assertThat(full.isAlive()).isTrue();
                assertThat(new DashboardSnapshots(path.toString()).snapshot()).isFalse();
                assertThat(dashboard.resolve("finance")).doesNotExist();
                statement.execute("COMMIT");
                assertThat(full.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(full.exitValue()).as(Files.readString(temp.resolve("backup.log"))).isZero();
            } finally {
                if (full.isAlive()) {
                    full.descendants().forEach(ProcessHandle::destroyForcibly);
                    full.destroyForcibly();
                    full.waitFor();
                }
            }
        }
        Path archive;
        try (var files = Files.list(temp.resolve("backups"))) {
            var archives = files.filter(file -> file.getFileName().toString().matches("dashboard-.*[.]db[.]gz"))
                    .toList();
            assertThat(archives).hasSize(1);
            archive = archives.getFirst();
        }
        var restored = temp.resolve("restored.db");
        try (var input = new java.util.zip.GZIPInputStream(Files.newInputStream(archive))) {
            Files.copy(input, restored);
        }
        var restoredDb = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + restored));
        assertThat(restoredDb.queryForObject("PRAGMA integrity_check", String.class)).isEqualTo("ok");
        assertThat(restoredDb.queryForObject("SELECT quota FROM recap_plans WHERE id='free'", Integer.class))
                .isEqualTo(17);
    }

    @Test
    void scheduleCatalogIsAppliedOnce(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("schedule.db");
        var prior = previousChangelogs(temp);
        var root = prior.resolve("db.changelog-root.yaml");
        Files.writeString(root, Files.readString(root).split("  - include:\n      file: schedule-limits.sql")[0]);
        migrate(url, prior);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("UPDATE recap_plans SET price=120 WHERE id='start'");
        migrate(url);
        assertThat(db.queryForList("SELECT schedule_limit FROM recap_plans WHERE enabled=1 ORDER BY price", Integer.class))
                .containsExactly(1, 5, 20, 100);
        assertThat(db.queryForObject("SELECT price FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(120);
        db.update("UPDATE recap_plans SET schedule_limit=17 WHERE id='plus'");
        migrate(url);
        assertThat(db.queryForObject("SELECT schedule_limit FROM recap_plans WHERE id='plus'", Integer.class)).isEqualTo(17);
    }

    private Path previousChangelogs(Path temp) throws Exception {
        var original = Path.of("src/main/resources/db/changelog");
        var prior = Files.createDirectory(temp.resolve("previous"));
        try (var files = Files.list(original)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, prior.resolve(file.getFileName()));
            }
        }
        return prior;
    }

    private void migrate(String url) throws Exception {
        migrate(url, Path.of("src/main/resources/db/changelog"));
    }

    private void migrate(String url, Path changelogs) throws Exception {
        migrate(url, changelogs, false);
    }

    private void migrate(String url, Path changelogs, boolean previousBilling) throws Exception {
        try (var connection = DriverManager.getConnection(url);
             var resources = new DirectoryResourceAccessor(changelogs)) {
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            var liquibase = new Liquibase("db.changelog-root.yaml", resources, database);
            liquibase.setChangeLogParameter("previousBilling", Boolean.toString(previousBilling));
            liquibase.update(new Contexts(), new LabelExpression());
        }
    }
}
