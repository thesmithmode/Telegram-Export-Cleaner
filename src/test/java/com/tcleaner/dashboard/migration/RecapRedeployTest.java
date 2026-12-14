package com.tcleaner.dashboard.migration;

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

import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

class RecapRedeployTest {
    @Test
    void redeployPreservesOwnerEditsUsageAndQueuedWork(@TempDir Path temp) throws Exception {
        String url = "jdbc:sqlite:" + temp.resolve("dashboard.db");
        migrate(url);
        var db = new JdbcTemplate(new DriverManagerDataSource(url));
        db.update("UPDATE recap_plans SET price=120,revision=revision+1 WHERE id='start'");
        db.update("INSERT INTO recap_overrides VALUES(42,'start',101)");
        db.update("INSERT INTO recap_free VALUES(42,unixepoch()+5000,10,7)");
        db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta) VALUES(42,'summary','free',-1)");
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen)
                VALUES(42,'daily','job','file',1,0,1,'free',1024,0,0)
                """);
        migrate(url);
        var restored = new JdbcTemplate(new DriverManagerDataSource(url));
        assertThat(restored.queryForObject("SELECT price FROM recap_plans WHERE id='start'", Integer.class)).isEqualTo(120);
        assertThat(restored.queryForObject("SELECT quota FROM recap_overrides WHERE owner=42", Integer.class)).isEqualTo(101);
        assertThat(restored.queryForObject("SELECT remaining FROM recap_free WHERE owner=42", Integer.class)).isEqualTo(7);
        assertThat(restored.queryForObject("SELECT delta FROM recap_usage WHERE owner=42", Integer.class)).isEqualTo(-1);
        assertThat(restored.queryForObject("SELECT stage FROM recap_jobs WHERE owner=42", String.class)).isEqualTo("queued");
    }

    private void migrate(String url) throws Exception {
        try (var connection = DriverManager.getConnection(url);
             var resources = new DirectoryResourceAccessor(Path.of("src/main/resources/db/changelog"))) {
            var database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
            new Liquibase("db.changelog-root.yaml", resources, database).update(new Contexts(), new LabelExpression());
        }
    }
}
