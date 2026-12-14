package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecapQuotaTest {
    private JdbcTemplate db;
    private AiVault vault;
    private RecapQuota quota;
    private String export;
    private final AiProviders.Model model = new AiProviders.Model("managed", 1024, null, null);

    @BeforeEach
    void init(@TempDir Path temp) {
        db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql"),
                new ClassPathResource("db/changelog/recap-quota.sql")).execute(db.getDataSource());
        db.execute("ALTER TABLE recap_orders ADD COLUMN plan_id TEXT");
        db.execute("CREATE TABLE recap_grants(id TEXT, owner INT, revoked INT, remaining INT, expires INT)");
        vault = RecapPassesTest.vault(db);
        quota = new RecapQuota(db, vault);
        export = vault.register(1, "example".getBytes());
    }

    private RecapQuota.Entry enqueue(RecapPasses.Pass pass, boolean bonus) {
        String id = quota.enqueue(1, pass, export, "question", model, bonus, bonus, 12, 0);
        assertThat(quota.queued(1)).isTrue();
        assertThat(vault.recovery(1, id)).isPresent();
        return quota.pending().getFirst();
    }

    @Test
    void freeClockStartsOnSuccessAndIncludesOnlyTwoQuestions() {
        var job = enqueue(quota.free(1), false);
        assertThatThrownBy(() -> enqueue(quota.free(1), false)).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(vault.recovery(1, job.id())).isPresent();
        quota.reserve(job, 100);
        assertThat(quota.free(1).expires()).isZero();
        quota.release(job);
        quota.release(job);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        var next = enqueue(quota.free(1), false);
        quota.reserve(next, 100);
        quota.complete(next, 100, 0, 100, () -> "ok");
        assertThat(quota.free(1).expires()).isPositive();
        for (int i = 0; i < 2; i++) {
            assertThat(quota.bonus(1, export)).isTrue();
            var question = enqueue(quota.free(1), true);
            quota.reserve(question, 100);
            quota.complete(question, 100, 0, 100, () -> "ok");
        }
        assertThat(quota.bonus(1, export)).isFalse();
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        var stale = enqueue(quota.free(1), true);
        assertThatThrownBy(() -> quota.reserve(stale, 100)).isInstanceOf(RecapPasses.Exhausted.class);
        quota.release(stale);
        db.update("UPDATE recap_free SET expires=unixepoch()-1");
        db.update("INSERT INTO recap_overrides VALUES(1,'free',17)");
        assertThat(quota.free(1).remaining()).isEqualTo(17);
    }

    @Test
    void paidHoldSurvivesRestartAndFailedCheckpointDoesNotDoubleCharge() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('x',1,100,100,1000,unixepoch(),3,'receipt',unixepoch()+1000,'start')
                """);
        var free = enqueue(quota.free(1), false);
        assertThatThrownBy(() -> quota.reserve(free, 10)).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(quota.cancel(1, free.id())).isTrue();
        var pass = new RecapPasses.Pass("x", 123, 3, 1000);
        var job = enqueue(pass, false);
        quota.reserve(job, 70_000);
        assertThat(balance()).isZero();
        quota = new RecapQuota(db, vault);
        assertThat(quota.pending().getFirst().stage()).isEqualTo("running");
        assertThatThrownBy(() -> quota.complete(job, 70_000, 60_000, 200, () -> {
            throw new AiVault.Unavailable();
        })).isInstanceOf(AiVault.Unavailable.class);
        quota.release(job);
        assertThat(balance()).isEqualTo(3);
        var retry = enqueue(pass, false);
        quota.reserve(retry, 70_000);
        quota.complete(retry, 70_000, 60_000, 200, () -> "answer");
        quota.release(retry);
        assertThat(balance()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT delta FROM recap_usage", Integer.class)).isEqualTo(-1);
        assertThat(quota.queued(1)).isFalse();
    }

    private int balance() {
        return db.queryForObject("SELECT remaining FROM recap_orders", Integer.class);
    }

    @Test
    void priceBoundaries() {
        assertThat(RecapQuota.points(24_576, 0)).isOne();
        assertThat(RecapQuota.points(24_577, 0)).isEqualTo(2);
        assertThat(RecapQuota.points(272_000, 0)).isEqualTo(12);
        assertThatThrownBy(() -> RecapQuota.points(272_001, 0)).isInstanceOf(AiVault.Unavailable.class);
    }
}
