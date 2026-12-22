package com.tcleaner.dashboard.migration;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

class SubscriptionDispatchMigrationTest {
    @Test
    void existingRunsDoNotReplayAndLegacyConfirmationSurvivesUpgrade(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        migrate(url, "db.changelog-master.sql");
        try (var db = DriverManager.getConnection(url); var statement = db.createStatement()) {
            statement.executeUpdate("INSERT INTO bot_users(bot_user_id,first_seen,last_seen) "
                    + "VALUES(42,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            statement.executeUpdate("INSERT INTO chats(id,canonical_chat_id,chat_id_raw,first_seen,last_seen) "
                    + "VALUES(9,'@fixture','@fixture',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            statement.executeUpdate("""
                    INSERT INTO chat_subscriptions(bot_user_id,chat_ref_id,period_hours,desired_time_msk,
                        since_date,last_run_at,last_confirm_at,confirm_sent_at,created_at,updated_at)
                    VALUES(42,9,24,'10:00',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
        }
        migrate(url, "db.changelog-root.yaml");
        migrate(url, "db.changelog-root.yaml");
        try (var db = DriverManager.getConnection(url); var statement = db.createStatement();
             var row = statement.executeQuery("SELECT * FROM chat_subscriptions WHERE bot_user_id=42")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString("last_run_at")).isNotNull();
            assertThat(row.getBoolean("dispatch_pending")).isFalse();
            assertThat(row.getBoolean("dispatch_revoked")).isFalse();
            assertThat(row.getString("confirm_sent_at")).isNotNull();
            assertThat(row.getString("confirm_token")).isNull();
        }
    }

    private void migrate(String url, String changelog) throws Exception {
        try (var db = DriverManager.getConnection(url); var resources = new ClassLoaderResourceAccessor()) {
            var database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(db));
            new Liquibase("db/changelog/" + changelog, resources, database)
                    .update(new Contexts(), new LabelExpression());
        }
    }
}
