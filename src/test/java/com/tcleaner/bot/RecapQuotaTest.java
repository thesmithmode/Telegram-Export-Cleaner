package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecapQuotaTest {
    private JdbcTemplate db;
    private AiVault vault;
    private RecapQuota quota;
    private String export;
    private final AiProviders.Model model = new AiProviders.Model("managed", 1024, null, null);

    @Test
    void concurrentQueueWritesReserveTheWalWriterAcrossTheRealConnectionPool(@TempDir Path folder) throws Exception {
        JdbcTemplate bootstrap = RecapPassesTest.database(folder);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(bootstrap.getDataSource());
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + folder.resolve("orders.db") + "?journal_mode=WAL&busy_timeout=5000");
        config.setMaximumPoolSize(10);
        try (HikariDataSource pool = new HikariDataSource(config)) {
            JdbcTemplate pooledDb = new JdbcTemplate(pool);
            pooledDb.update("INSERT INTO ai_credentials(owner,provider,revision,verified,secret,key_id) "
                    + "VALUES(999,'openai','sentinel',0,zeroblob(16),'sentinel')");
            JdbcTemplate competingDb = new JdbcTemplate(new DriverManagerDataSource(
                    "jdbc:sqlite:" + folder.resolve("orders.db") + "?busy_timeout=0"));
            competingDb.execute("PRAGMA journal_mode=WAL");
            var competed = new java.util.concurrent.atomic.AtomicBoolean();
            var competingWriteBlocked = new java.util.concurrent.atomic.AtomicBoolean();
            JdbcTemplate vaultDb = new JdbcTemplate(pool) {
                @Override
                public <T> java.util.List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper,
                                                   Object... args) {
                    var rows = super.query(sql, mapper, args);
                    if (!competed.get() && sql.startsWith("SELECT provider, revision, verified FROM ai_credentials")
                            && args.length == 1 && ((Number) args[0]).longValue() == 500) {
                        competed.set(true);
                        try {
                            competingDb.update("UPDATE ai_credentials SET verified=1-verified WHERE owner=999");
                        } catch (org.springframework.dao.DataAccessException busy) {
                            assertThat(busy.getMostSpecificCause()).hasMessageContaining("SQLITE_BUSY");
                            competingWriteBlocked.set(true);
                        }
                    }
                    return rows;
                }
            };
            AiVault pooledVault = RecapPassesTest.vault(vaultDb);
            RecapQuota pooledQuota = new RecapQuota(pooledDb, pooledVault);
            var profileTx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool));
            boolean saved = Boolean.TRUE.equals(profileTx.execute(status -> pooledVault.saveConnection(500, "openai", null,
                    new byte[]{17, 42}, model)));
            assertThat(saved).isTrue();
            assertThat(competed).isTrue();
            assertThat(competingWriteBlocked).isTrue();
            var exports = new java.util.ArrayList<String>();
            for (int owner = 100; owner < 108; owner++) exports.add(pooledVault.register(owner, ("data" + owner).getBytes()));
            CountDownLatch ready = new CountDownLatch(8);
            CountDownLatch start = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(8)) {
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
                for (int i = 0; i < 8; i++) {
                    final int owner = 100 + i;
                    final String exportId = exports.get(i);
                    tasks.add(executor.submit(() -> {
                        ready.countDown();
                        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                        return pooledQuota.enqueue(owner, pooledQuota.free(owner), exportId, "question", model,
                                false, false, 12, 0);
                    }));
                }
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                for (var task : tasks) assertThat(task.get(15, TimeUnit.SECONDS)).isNotBlank();
            }
            assertThat(pooledDb.queryForObject("SELECT COUNT(*) FROM recap_jobs", Integer.class)).isEqualTo(8);
            CountDownLatch profileReady = new CountDownLatch(8);
            CountDownLatch profileStart = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(8)) {
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 8; i++) {
                    final byte[] key = new byte[]{(byte) i, 42};
                    tasks.add(executor.submit(() -> {
                        profileReady.countDown();
                        if (!profileStart.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                        return profileTx.execute(status -> pooledVault.saveConnection(501, "openai", null, key, model));
                    }));
                }
                assertThat(profileReady.await(5, TimeUnit.SECONDS)).isTrue();
                profileStart.countDown();
                for (var task : tasks) assertThat(task.get(15, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(pooledDb.queryForObject("PRAGMA journal_mode", String.class)).isEqualToIgnoringCase("wal");
        }
    }

    @BeforeEach
    void init(@TempDir Path temp) {
        db = RecapPassesTest.database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(db.getDataSource());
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

    private void deliver(RecapQuota.Entry job, int tokens, int cached, int output) {
        var id = quota.checkpoint(job, tokens, cached, output, () -> vault.rememberRecap(1, export,
                new AiVault.Credential("managed", job.order(), true), "question", false, model, "answer"));
        assertThat(quota.pendingExport(1)).contains(export);
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.delivered(1, export, id)).isTrue();
        assertThat(quota.delivered(1, export, id)).isFalse();
    }

    @Test
    void refreshesTheScreenAfterAQueueSnapshotAndPersistsTheRunningReplacement() {
        var queued = enqueue(quota.free(1), false);
        assertThat(quota.bindScreen(2, queued.id(), 88)).isFalse();
        assertThat(quota.bindScreen(1, queued.id(), 89)).isTrue();
        assertThat(quota.current(queued).orElseThrow().screen()).isEqualTo(89);
        quota.reserve(queued, 100);
        assertThat(quota.current(queued)).isEmpty();
        assertThat(quota.bindScreen(1, queued.id(), 90)).isTrue();
        var running = quota.pending().getFirst();
        assertThat(running.screen()).isEqualTo(90);
        quota.release(running);
        assertThat(quota.bindScreen(1, queued.id(), 91)).isFalse();
    }

    @Test
    void permanentlyUndeliverableAnswerReturnsHoldWithoutStartingPeriod() {
        var job = enqueue(quota.free(1), false);
        quota.reserve(job, 100);
        quota.checkpoint(job, 100, 0, 10, () -> vault.rememberRecap(1, export,
                new AiVault.Credential("managed", job.order(), true), "question", false, model, "answer"));
        quota.purge();
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        db.update("UPDATE ai_recap_recovery SET expires_at=1");
        quota.purge();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        assertThat(quota.free(1).expires()).isZero();
        assertThat(quota.queued(1)).isFalse();
    }

    @Test
    void pausedFreePlanDoesNotIssueAnotherPeriod() {
        db.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        assertThat(quota.free(1).remaining()).isZero();
        db.update("INSERT INTO recap_free VALUES(1,unixepoch()+500,10,3)");
        assertThat(quota.free(1).remaining()).isZero();
        assertThat(db.queryForObject("SELECT remaining FROM recap_free WHERE owner=1", Integer.class)).isEqualTo(3);
        var stale = enqueue(quota.free(1), false);
        assertThatThrownBy(() -> quota.reserve(stale, 100)).isInstanceOf(RecapPasses.Exhausted.class);
        quota.release(stale);
        db.update("UPDATE recap_free SET expires=unixepoch()-1");
        assertThat(quota.free(1).remaining()).isZero();
        db.update("UPDATE recap_plans SET enabled=1 WHERE id='free'");
        assertThat(quota.free(1).remaining()).isEqualTo(10);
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
        deliver(next, 100, 0, 100);
        assertThat(quota.free(1).expires()).isPositive();
        for (int i = 0; i < 2; i++) {
            assertThat(quota.bonus(1, export)).isTrue();
            var question = enqueue(quota.free(1), true);
            quota.reserve(question, 100);
            deliver(question, 100, 0, 100);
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
    void godModeNeverReservesOrChargesAndCanBeRevokedBeforeExecution() {
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        var pass = new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, AiVault.MAX_BYTES);
        var job = enqueue(pass, false);
        quota.reserve(job, 70000);
        quota.release(job);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        var next = enqueue(pass, false);
        quota.reserve(next, 70000);
        deliver(next, 70000, 0, 20);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        var stale = enqueue(pass, false);
        db.update("UPDATE export_premium SET god_mode=0 WHERE owner=1");
        db.update("INSERT INTO recap_free VALUES(1,0,10,0)");
        assertThatThrownBy(() -> quota.reserve(stale, 100)).isInstanceOf(RecapPasses.Exhausted.class);
        quota.release(stale);
        assertThat(quota.free(1).remaining()).isZero();
    }

    @Test
    void revokedSummaryReservesAndRestoresOnlyTheFreeHoldEvenWithAStaleSnapshot() {
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        var job = enqueue(new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, AiVault.MAX_BYTES), false);
        db.update("UPDATE export_premium SET god_mode=0 WHERE owner=1");
        quota.reserve(job, 100);
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        assertThat(quota.pending().getFirst().order()).isEqualTo(RecapPasses.FREE);
        db.update("UPDATE export_premium SET god_mode=1 WHERE owner=1");
        quota.release(job);
        quota.release(job);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
    }

    @Test
    void revokedQuestionMayUseOnlyAnIncludedBonusAndNeverFallsBackToACharge() {
        var pass = new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, AiVault.MAX_BYTES);
        quota.enqueue(1, pass, export, "question", model, true, false, 12, 0);
        var job = quota.pending().getFirst();
        assertThatThrownBy(() -> quota.reserve(job, 100)).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        db.update("INSERT INTO recap_bonus VALUES(1,?,unixepoch()+300,1)", export);
        quota.reserve(job, 100);
        assertThat(quota.bonus(1, export)).isFalse();
        assertThat(quota.pending().getFirst().bonus()).isTrue();
        quota.release(job);
        assertThat(quota.bonus(1, export)).isTrue();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
    }

    @Test
    void prepaidFuturePeriodDoesNotBlockCurrentFreeBalance() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('x',1,100,100,1000,unixepoch(),3,'receipt',unixepoch()+2595600,'start')
                """);
        var job = enqueue(quota.free(1), false);
        quota.reserve(job, 100);
        deliver(job, 100, 0, 20);
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        assertThat(balance()).isEqualTo(3);
    }

    @Test
    void paidHoldSurvivesRestartAndFailedCheckpointDoesNotDoubleCharge() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('x',1,100,100,1000,unixepoch(),3,'receipt',unixepoch()+1000,'start')
                """);
        var free = enqueue(quota.free(1), false);
        quota.reserve(free, 10);
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        assertThat(balance()).isEqualTo(3);
        quota.release(free);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        var pass = new RecapPasses.Pass("x", 123, 3, 1000);
        var job = enqueue(pass, false);
        quota.reserve(job, 70_000);
        assertThat(balance()).isZero();
        quota = new RecapQuota(db, vault);
        assertThat(quota.pending().getFirst().stage()).isEqualTo("running");
        assertThatThrownBy(() -> quota.checkpoint(job, 70_000, 60_000, 200, () -> {
            throw new AiVault.Unavailable();
        })).isInstanceOf(AiVault.Unavailable.class);
        quota.release(job);
        assertThat(balance()).isEqualTo(3);
        var retry = enqueue(pass, false);
        quota.reserve(retry, 70_000);
        deliver(retry, 70_000, 60_000, 200);
        quota.release(retry);
        assertThat(balance()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT delta FROM recap_usage", Integer.class)).isEqualTo(-1);
        assertThat(quota.queued(1)).isFalse();
    }

    @Test
    void splitHoldsSurviveRestartAndDiscountRestoresNewestCreditsFirst() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('z',1,100,100,1000,unixepoch(),1,'old',unixepoch()+1000,'start'),
                       ('a',1,300,320,1000,unixepoch(),3,'new',unixepoch()+2000,'plus')
                """);
        var pass = new RecapPasses.Pass("a", 123, 4, 1000);
        assertThat(quota.legacy(pass)).isFalse();
        var job = enqueue(pass, false);
        assertThatThrownBy(() -> quota.reserve(job, 120000)).isInstanceOf(RecapPasses.Exhausted.class);
        quota.reserve(job, 70000);
        String balances = "SELECT remaining FROM recap_orders ORDER BY expires";
        assertThat(db.queryForList(balances, Integer.class)).containsExactly(0,1);
        quota = new RecapQuota(db,vault);
        quota.release(job);
        quota.release(job);
        assertThat(db.queryForList(balances, Integer.class)).containsExactly(1,3);
        var retry = enqueue(pass,false);
        quota.reserve(retry,70000);
        deliver(retry,70000,60000,200);
        assertThat(db.queryForList(balances, Integer.class)).containsExactly(0,3);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_job_allocations",Integer.class)).isZero();
    }

    @Test
    void grantsAndPaidOrdersSpendByExpiryAndReleaseOnlyOnce() {
        db.update("INSERT INTO recap_grants VALUES('comp',1,unixepoch()+500,2,2,'plus',0,0)");
        db.update("INSERT INTO recap_grants VALUES('gift',1,unixepoch()+1000,3,3,'plus',0,0)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('paid',1,300,320,1000,unixepoch(),4,'paid-charge',unixepoch()+2000,'plus')
                """);
        var job = enqueue(new RecapPasses.Pass("paid", 123, 9, 1000), false);
        quota.reserve(job, 130000);
        assertThat(db.queryForList("SELECT remaining FROM recap_grants ORDER BY expires", Integer.class)).containsExactly(0, 0);
        assertThat(balance()).isEqualTo(3);
        quota.release(job);
        quota.release(job);
        assertThat(db.queryForList("SELECT remaining FROM recap_grants ORDER BY expires", Integer.class)).containsExactly(2, 3);
        assertThat(balance()).isEqualTo(4);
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

    @Test
    void giftedAccessAllowsFreeRequestsAndSurvivesRevocationDuringGeneration() {
        db.update("INSERT INTO recap_grants VALUES('bonus',1,unixepoch()+500,4,4,'plus',0,0)");
        var free = enqueue(quota.free(1), false);
        quota.reserve(free, 10);
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        quota.release(free);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        var grant = new RecapPasses.Pass("grant:bonus", 123, 4, 1000);
        assertThat(quota.legacy(grant)).isFalse();
        var job = enqueue(grant, false);
        quota.reserve(job, 50_000);
        db.update("UPDATE recap_grants SET revoked=1");
        quota.release(job);
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants",Integer.class)).isEqualTo(4);
        var rejected = enqueue(grant, false);
        assertThatThrownBy(() -> quota.reserve(rejected, 1)).isInstanceOf(RecapPasses.Exhausted.class);
        quota.release(rejected);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
    }

    @Test
    void failedBonusAndExpiredBonusNeverSpendOrdinaryAllowance() {
        db.update("INSERT INTO recap_bonus VALUES(1,?,unixepoch()+300,1)",export);
        var job = enqueue(quota.free(1),true);
        quota.reserve(job,123);
        assertThat(quota.bonus(1,export)).isFalse();
        quota.release(job);
        assertThat(quota.bonus(1,export)).isTrue();
        db.update("UPDATE recap_bonus SET expires=unixepoch()-1");
        quota.purge();
        assertThat(quota.bonus(1,export)).isFalse();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
    }

    @Test
    void legacyPassKeepsOneUnitWhileNewPlanRejectsChargeOverConfirmedCeiling() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('x',1,100,3,1000,unixepoch(),3,'receipt',unixepoch()+1000)
                """);
        var pass = new RecapPasses.Pass("x",123,3,1000);
        assertThat(quota.legacy(pass)).isTrue();
        quota.enqueue(1,pass,export,"question",model,true,false,1,0);
        var old = quota.pending().getFirst();
        assertThatThrownBy(() -> quota.reserve(old, 272_001)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(balance()).isEqualTo(3);
        quota.reserve(old,50_000);
        deliver(old,50_000,0,20);
        assertThat(balance()).isEqualTo(2);
        db.update("UPDATE recap_orders SET plan_id='start'");
        assertThat(quota.legacy(pass)).isFalse();
        quota.enqueue(1,pass,export,"question",model,true,false,1,0);
        var job = quota.pending().getFirst();
        assertThatThrownBy(() -> quota.reserve(job,50_000)).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(quota.cancel(2,job.id())).isFalse();
        assertThat(quota.cancel(1,job.id())).isTrue();
        assertThat(balance()).isEqualTo(2);
    }

    @Test
    void unapprovedFreeAndLegacyFollowupChargesAreRejectedWithoutSpending() {
        var free = quota.free(1);
        assertThat(quota.legacy(new RecapPasses.Pass("grant:gift", 0, 1, 1000))).isFalse();
        quota.enqueue(1, free, export, "question", model, false, false, 0, 0);
        var freeJob = quota.pending().getFirst();
        assertThatThrownBy(() -> quota.reserve(freeJob, 100)).isInstanceOf(RecapPasses.Exhausted.class);
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        assertThat(quota.cancel(1, freeJob.id())).isTrue();
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('old',1,100,3,1000,unixepoch(),3,'receipt',unixepoch()+1000)
                """);
        quota.enqueue(1, new RecapPasses.Pass("old", 0, 3, 1000), export, "question", model,
                true, false, 0, 0, null, true);
        var legacyJob = quota.pending().getFirst();
        assertThatThrownBy(() -> quota.reserve(legacyJob, 100)).isInstanceOf(RecapPasses.Exhausted.class)
                .isNotInstanceOf(RecapQuota.QuoteIncreased.class);
        assertThat(balance()).isEqualTo(3);
        assertThat(quota.cancel(1, legacyJob.id())).isTrue();
    }

    @Test
    void invalidUsageCannotReduceThePrice() {
        assertThatThrownBy(() -> RecapQuota.points(0,0)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> RecapQuota.points(1,-1)).isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> RecapQuota.points(10,11)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void purgeOnlyRemovesExpiredDraftsAndPreservesPotentialReceipts() {
        db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,created,pre_checkout)
                VALUES ('draft',1,'start',100,100,1,unixepoch()-1801,NULL),
                       ('fresh',2,'start',100,100,1,unixepoch(),NULL),
                       ('approved',3,'start',100,100,1,unixepoch()-3600,'ok')
                """);
        quota.purge();
        assertThat(db.queryForList("SELECT payload FROM recap_checkouts",String.class))
                .containsExactlyInAnyOrder("approved","fresh");
    }

    @Test
    void sharedHoldUsesExpiringGiftThenPaidCreditsAndRestoresEachSource() {
        db.update("INSERT INTO recap_grants VALUES('gift',1,unixepoch()+500,2,2,'plus',0,1)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('a',1,100,100,1000,unixepoch(),3,'paid',unixepoch()+1000,'start')
                """);
        var job = enqueue(new RecapPasses.Pass("a", 123, 5, 1000), false);
        quota.reserve(job, 70000);
        assertThat(balance()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants", Integer.class)).isZero();
        quota.release(job);
        assertThat(balance()).isEqualTo(3);
        assertThat(db.queryForObject("SELECT remaining FROM recap_grants", Integer.class)).isEqualTo(2);
    }

    @Test
    void legacyHoldWithoutAllocationsIsReleasedOnceOnRestart() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('old',1,100,3,1000,unixepoch(),1,'receipt',unixepoch()+1000)
                """);
        var job = enqueue(new RecapPasses.Pass("old", 123, 1, 1000), false);
        quota.reserve(job, 1000);
        assertThat(balance()).isZero();
        new RecapQuota(db,vault).release(job);
        quota.release(job);
        assertThat(balance()).isOne();
    }

    @Test
    void compensationGiftAndPaymentKeepTheirOwnExpiryAndRefundExactlyOnce() {
        db.update("INSERT INTO recap_grants VALUES('outage',1,unixepoch()+500,2,2,'compensation',0,0)");
        db.update("INSERT INTO recap_grants VALUES('gift',1,unixepoch()+1000,3,3,'plus',0,1)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('a',1,100,100,1000,unixepoch(),4,'paid',unixepoch()+2000,'start')
                """);
        var pass = new RecapPasses.Pass("a", 123, 9, 1000);
        var job = enqueue(pass, false);
        int tokens = com.tcleaner.ai.OpenAiRecapService.INPUT_PER_CREDIT * 6;
        quota.reserve(job, tokens);
        assertThat(balance()).isEqualTo(3);
        assertThat(db.queryForList("SELECT remaining FROM recap_grants ORDER BY expires", Integer.class))
                .containsExactly(0,0);
        quota.release(job);
        quota.release(job);
        assertThat(balance()).isEqualTo(4);
        assertThat(db.queryForList("SELECT remaining FROM recap_grants ORDER BY expires", Integer.class))
                .containsExactly(2,3);
        var next = enqueue(pass, false);
        quota.reserve(next, tokens);
        deliver(next, tokens, 0, 10);
        assertThat(balance()).isEqualTo(3);
        assertThat(db.queryForObject("SELECT delta FROM recap_usage", Integer.class)).isEqualTo(-6);
    }

    @Test
    void cancellingAPromotedBonusQuestionCannotCreateAnExtraBonus() {
        db.update("INSERT INTO recap_bonus VALUES(1,?,unixepoch()+300,1)", export);
        var job = enqueue(quota.free(1), true);
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        quota.reserve(job, 40000);
        assertThat(db.queryForObject("SELECT bonus FROM recap_jobs", Integer.class)).isZero();
        quota.release(job);
        quota.release(job);
        assertThat(db.queryForObject("SELECT remaining FROM recap_bonus", Integer.class)).isOne();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
    }

    @Test
    void grantingGodModeAfterPaidReservationRefundsAnUndeliveredAnswerExactlyOnce() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',1,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """);
        var job = enqueue(new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES), false);
        quota.reserve(job, 100);
        assertThat(balance()).isEqualTo(99);
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        quota.checkpoint(job, 100, 0, 10, () -> vault.rememberRecap(1, export,
                new AiVault.Credential("managed", job.order(), true), "question", false, model, "answer"));
        db.update("UPDATE ai_recap_recovery SET expires_at=1");
        quota.purge();
        quota.purge();
        assertThat(balance()).isEqualTo(100);
        assertThat(quota.queued(1)).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
    }

    @Test
    void grantingGodModeAfterReservationKeepsTheOriginalFreeCharge() {
        var job = enqueue(quota.free(1), false);
        quota.reserve(job, 100);
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        deliver(job, 100, 0, 20);
        assertThat(quota.free(1).remaining()).isEqualTo(9);
        assertThat(quota.bonus(1, export)).isTrue();
        assertThat(db.queryForObject("SELECT delta FROM recap_usage", Integer.class)).isEqualTo(-1);
    }

    @Test
    void grantedGodModeProtectsFreeAndPaidJobsQueuedBeforeTheGrant() {
        var free = enqueue(quota.free(1), false);
        db.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(1,'fixture',1)");
        quota.reserve(free, 100);
        assertThat(db.queryForObject("SELECT order_id FROM recap_jobs", String.class)).isEqualTo(RecapPasses.GOD);
        deliver(free, 100, 0, 20);
        assertThat(quota.bonus(1, export)).isFalse();
        assertThat(quota.free(1).remaining()).isEqualTo(10);
        db.update("UPDATE export_premium SET god_mode=0 WHERE owner=1");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',1,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """);
        var paid = enqueue(new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES), false);
        db.update("UPDATE export_premium SET god_mode=1 WHERE owner=1");
        quota.reserve(paid, 40000);
        assertThat(db.queryForObject("SELECT cost FROM recap_jobs", Integer.class)).isZero();
        db.update("UPDATE export_premium SET god_mode=0 WHERE owner=1");
        deliver(paid, 40000, 0, 30);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(100);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_job_allocations", Integer.class)).isZero();
        assertThat(quota.queued(1)).isFalse();
    }
}
