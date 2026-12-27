package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;

import static com.tcleaner.bot.RecapPasses.FREE;

/** SQLite is authoritative. A job references the existing encrypted recovery record, never a key or a prompt. */
@Service
class RecapQuota {
    static final int MAX_BYTES = AiVault.MAX_BYTES;
    private static final int MAX_JOBS = 500;
    static final class QueueFull extends RecapPasses.Exhausted { }
    private static final int UNIT = com.tcleaner.ai.OpenAiRecapService.INPUT_PER_CREDIT;
    private final JdbcTemplate db;
    private final AiVault vault;
    private final TransactionTemplate tx;

    RecapQuota(JdbcTemplate db, AiVault vault) {
        this.db = db;
        this.vault = vault;
        tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
    }

    record Entry(long owner, String id, String order, String export, boolean question, boolean bonus,
                 int ceiling, long period, int screen, String stage, int cost, ScheduledRecaps.Dispatch schedule, boolean followup) { }

    static int points(int tokens, int cached) {
        if (tokens < 1 || tokens > 272_000 || cached < 0 || cached > tokens) throw new AiVault.Unavailable();
        return Math.ceilDiv(tokens * 10 - cached * 9, UNIT * 10);
    }

    RecapPasses.Pass free(long owner) {
        return db.queryForObject("""
                SELECT CASE WHEN f.expires>unixepoch() THEN f.expires ELSE 0 END,
                       CASE WHEN p.enabled=0 THEN 0
                            WHEN f.expires=0 OR f.expires>unixepoch() THEN f.remaining
                            ELSE coalesce(o.quota,p.quota) END
                FROM recap_plans p LEFT JOIN recap_free f ON f.owner=?
                LEFT JOIN recap_overrides o ON o.owner=? AND o.plan_id=p.id
                WHERE p.id='free'
                """, (rs, i) -> new RecapPasses.Pass(FREE, rs.getLong(1), rs.getInt(2), MAX_BYTES), owner, owner);
    }

    boolean freeEnabled() {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_plans WHERE id='free' AND enabled=1)", Boolean.class));
    }

    boolean bonus(long owner, String export) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM recap_bonus WHERE owner=? AND export_id=?
                    AND remaining>0 AND expires>unixepoch())
                """, Boolean.class, owner, export));
    }

    String enqueue(long owner, RecapPasses.Pass pass, String export, String instruction, AiProviders.Model model,
                   boolean question, boolean bonus, int ceiling, int screen) {
        return enqueue(owner, pass, export, instruction, model, question, bonus, ceiling, screen, null);
    }

    String enqueue(long owner, RecapPasses.Pass pass, String export, String instruction, AiProviders.Model model,
                   boolean question, boolean bonus, int ceiling, int screen, ScheduledRecaps.Dispatch schedule) {
        return enqueue(owner, pass, export, instruction, model, question, bonus, ceiling, screen, schedule, false);
    }

    String enqueue(long owner, RecapPasses.Pass pass, String export, String instruction, AiProviders.Model model,
                   boolean question, boolean bonus, int ceiling, int screen, ScheduledRecaps.Dispatch schedule,
                   boolean followup) {
        return tx.execute(status -> {
            String id = vault.rememberRecap(owner, export, new AiVault.Credential("managed", pass.id(), true),
                    instruction, true, model);
            String plan = RecapPasses.GOD.equals(pass.id()) ? "god" : FREE.equals(pass.id()) ? "free" : pass.id().startsWith("grant:") ? "gift" :
                    db.queryForObject("SELECT coalesce(plan_id,'legacy') FROM recap_orders WHERE owner=? AND id=?",
                            String.class, owner, pass.id());
            int inserted = db.update("""
                    INSERT INTO recap_jobs(owner,id,order_id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen,
                                           schedule_revision,schedule_run,followup)
                    SELECT ?,?,?,?,?,?,?,?,byte_count,?,?,?,?,? FROM ai_exports
                    WHERE id=? AND owner=? AND byte_count<=? AND (SELECT count(*) FROM recap_jobs)<?
                    ON CONFLICT(owner) DO NOTHING
                    """, owner, id, pass.id(), export, question, bonus, ceiling, plan, pass.expires(), screen,
                    schedule == null ? null : schedule.revision(), schedule == null ? null : schedule.run(), followup,
                    export, owner, MAX_BYTES, MAX_JOBS);
            if (inserted == 0 && db.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class) >= MAX_JOBS) {
                throw new QueueFull();
            }
            require(inserted);
            return id;
        });
    }

    boolean bindScreen(long owner, String id, int messageId) {
        return db.update("UPDATE recap_jobs SET screen=? WHERE owner=? AND id=?",
                messageId, owner, id) == 1;
    }

    List<Entry> pending() {
        // Enqueue caps the queue at 500. A shorter prefix can starve all later
        // users when the first conversations are locked by unrelated requests.
        return entries("WHERE stage<>'delivery' ORDER BY created,rowid");
    }

    private List<Entry> entries(String condition, Object... args) {
        return db.query("""
                SELECT owner,id,order_id,export_id,question,bonus,ceiling,period,screen,stage,cost,schedule_revision,schedule_run,followup
                FROM recap_jobs
                """ + condition, (r, i) -> new Entry(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                r.getBoolean(5), r.getBoolean(6), r.getInt(7), r.getLong(8), r.getInt(9), r.getString(10), r.getInt(11),
                r.getString(12) == null ? null : new ScheduledRecaps.Dispatch(r.getString(12), r.getLong(13)), r.getBoolean(14)), args);
    }

    boolean legacy(RecapPasses.Pass pass) {
        return !RecapPasses.GOD.equals(pass.id()) && !FREE.equals(pass.id()) && !pass.id().startsWith("grant:") && Boolean.TRUE.equals(
                db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_orders WHERE id=? AND plan_id IS NULL)",
                        Boolean.class, pass.id()));
    }

    java.util.Optional<Entry> current(Entry job) {
        return entries("WHERE owner=? AND id=? AND stage=?", job.owner, job.id, job.stage).stream().findFirst();
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3_600_000)
    void purge() {
        for (var job : entries("""
                WHERE stage='delivery' AND NOT EXISTS(
                    SELECT 1 FROM ai_recap_recovery r WHERE r.owner=recap_jobs.owner
                      AND r.export_id=recap_jobs.export_id AND r.unsent IS NOT NULL AND r.expires_at>unixepoch())
                """)) {
            tx.executeWithoutResult(status -> {
                if (db.update("UPDATE recap_jobs SET stage='running' WHERE id=? AND stage='delivery'", job.id) == 1) {
                    release(job);
                }
            });
        }
        db.update("DELETE FROM recap_checkouts WHERE pre_checkout IS NULL AND created<=unixepoch()-1800");
        db.update("DELETE FROM recap_bonus WHERE expires<=unixepoch()");
        db.update("DELETE FROM recap_usage WHERE created<unixepoch('now','-12 months')");
    }

    boolean queuedExport(long owner, String exportId) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_jobs WHERE owner=? AND export_id=?)", Boolean.class, owner, exportId));
    }

    boolean queued(long owner) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_jobs WHERE owner=?)",
                Boolean.class, owner));
    }

    java.util.Optional<Integer> cancelPending(long owner) {
        return db.query("DELETE FROM recap_jobs WHERE owner=? AND stage='queued' RETURNING screen",
                (rs, row) -> rs.getInt(1), owner).stream().findFirst();
    }

    boolean cancel(long owner, String id) {
        return db.update("DELETE FROM recap_jobs WHERE owner=? AND id=? AND stage='queued'", owner, id) == 1;
    }

    private static void require(int changed) {
        if (changed != 1) throw new RecapPasses.Exhausted();
    }

    static final class QuoteIncreased extends RuntimeException {
        final int cost;
        QuoteIncreased(int cost) { this.cost = cost; }
    }

    String reserve(Entry job, int tokens) {
        return tx.execute(status -> {
            // Acquire the SQLite writer before reading rights. The resulting terms belong to this run.
            require(db.update("UPDATE recap_jobs SET stage='running' WHERE owner=? AND id=? AND stage='queued'",
                    job.owner, job.id));
            if (Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM god_mode WHERE owner=?)", Boolean.class, job.owner))) {
                require(db.update("""
                        UPDATE recap_jobs SET order_id=?,plan_id='god',bonus=0,cost=0,period=0,ceiling=0 WHERE id=?
                        """, RecapPasses.GOD, job.id));
                return RecapPasses.GOD;
            }
            if (FREE.equals(job.order) || RecapPasses.GOD.equals(job.order)) {
                // A God Mode request never approved paid credits or a charge for a question.
                reserveFree(job, RecapPasses.GOD.equals(job.order) ? job.question : job.bonus);
                return FREE;
            }
            boolean legacy = legacyOrder(job.order);
            int cost = points(tokens, 0);
            if (legacy && job.ceiling == 1) cost = 1;
            if (cost > job.ceiling) {
                if (job.followup && !legacy) throw new QuoteIncreased(cost);
                throw new RecapPasses.Exhausted();
            }
            require(db.update("UPDATE recap_jobs SET cost=? WHERE id=?", cost, job.id));
            if (legacy) changePaid(job.owner, job.order, -cost);
            else reserveRecurring(job, cost);
            return job.order;
        });
    }

    private void reserveFree(Entry job, boolean bonus) {
        if (!freeEnabled()) throw new RecapPasses.Exhausted();
        var pass = free(job.owner);
        if (bonus) {
            require(db.update("""
                    UPDATE recap_bonus SET remaining=remaining-1 WHERE owner=? AND export_id=?
                      AND remaining>0 AND expires>unixepoch()
                    """, job.owner, job.export));
        } else {
            if (FREE.equals(job.order) && job.ceiling < 1) throw new RecapPasses.Exhausted();
            db.update("""
                    INSERT INTO recap_free(owner,quota,remaining) VALUES(?,?,?)
                    ON CONFLICT(owner) DO UPDATE SET quota=excluded.quota,remaining=excluded.remaining,expires=0
                    WHERE expires>0 AND expires<=unixepoch()
                    """, job.owner, pass.remaining(), pass.remaining());
            require(db.update("UPDATE recap_free SET remaining=remaining-1 WHERE owner=? AND remaining>0", job.owner));
        }
        require(db.update("""
                UPDATE recap_jobs SET order_id=?,plan_id='free',bonus=?,cost=?,period=?,ceiling=? WHERE id=?
                """, FREE, bonus, bonus ? 0 : 1, pass.expires(), bonus ? 0 : 1, job.id));
    }

    private boolean legacyOrder(String id) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_orders WHERE id=? AND plan_id IS NULL)", Boolean.class, id));
    }

    private record Allocation(String order, int points) { }

    private void reserveRecurring(Entry job, int cost) {
        var orders = db.query("""
                SELECT id,remaining,expires FROM recap_orders WHERE owner=? AND plan_id IS NOT NULL
                  AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND expires<=unixepoch()+2592000 AND remaining>0
                UNION ALL
                SELECT 'grant:'||id,remaining,expires FROM recap_grants
                  WHERE owner=? AND revoked=0 AND expires>unixepoch() AND remaining>0
                ORDER BY expires,id
                """, (r,i) -> new Allocation(r.getString(1),r.getInt(2)), job.owner,job.owner);
        int left = cost;
        for (var order : orders) {
            int take = Math.min(left, order.points());
            changePaid(job.owner, order.order(), -take);
            db.update("INSERT INTO recap_job_allocations(job_id,order_id,points) VALUES(?,?,?)",
                    job.id, order.order(), take);
            left -= take;
            if (left == 0) return;
        }
        throw new RecapPasses.Exhausted();
    }

    // Undo the latest-expiring holds first, leaving the earliest credits spent.
    private void returnPaid(Entry job, int amount) {
        record Hold(String order, int points, int revoked) {}
        var allocations = db.query("""
                SELECT a.order_id,a.points,a.revoked FROM recap_job_allocations a
                LEFT JOIN recap_orders o ON o.id=a.order_id
                LEFT JOIN recap_grants g ON g.id=substr(a.order_id,7) AND a.order_id LIKE 'grant:%'
                WHERE a.job_id=? ORDER BY COALESCE(o.expires,g.expires) DESC,a.order_id DESC
                """, (r,i) -> new Hold(r.getString(1),r.getInt(2),r.getInt(3)), job.id);
        if (allocations.isEmpty()) {
            changePaid(job.owner, job.order, amount); // gifts, legacy passes and holds created before migration
            return;
        }
        int left = amount;
        for (var allocation : allocations) {
            int refund = Math.min(left, allocation.points());
            int credit = refund - allocation.revoked();
            if (credit > 0) changePaid(job.owner, allocation.order(), credit);
            left -= refund;
            if (left == 0) return;
        }
        throw new IllegalStateException("Allocation return exceeds held points");
    }

    private void changePaid(long owner, String order, int delta) {
        if (order.startsWith("grant:")) {
            require(db.update("""
                    UPDATE recap_grants SET remaining=remaining+? WHERE owner=? AND id=? AND remaining+?>=0
                    AND (? >= 0 OR (revoked=0 AND expires>unixepoch()))
                    """, delta, owner, order.substring(6), delta, delta));
        } else {
            require(db.update("""
                    UPDATE recap_orders SET remaining=remaining+? WHERE owner=? AND id=? AND remaining+?>=0
                    AND (? >= 0 OR (charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                        AND expires<=unixepoch()+2592000))
                    """, delta, owner, order, delta, delta));
        }
    }

    void release(Entry job) {
        tx.executeWithoutResult(status -> {
            // The caller can still hold the queued snapshot after a grant or revocation.
            record Hold(String order, boolean bonus, int cost) {}
            var held = db.query("""
                    DELETE FROM recap_jobs WHERE owner=? AND id=? AND stage='running' RETURNING order_id,bonus,cost
                    """, (rs, i) -> new Hold(rs.getString(1), rs.getBoolean(2), rs.getInt(3)),
                    job.owner, job.id).stream().findFirst();
            if (held.isEmpty()) {
                cancel(job.owner, job.id);
                return;
            }
            var hold = held.get();
            if (RecapPasses.GOD.equals(hold.order())) return;
            if (hold.bonus()) {
                db.update("UPDATE recap_bonus SET remaining=remaining+1 WHERE owner=? AND export_id=?", job.owner, job.export);
            } else if (FREE.equals(hold.order())) {
                db.update("UPDATE recap_free SET remaining=remaining+1 WHERE owner=?", job.owner);
            } else {
                returnPaid(job, hold.cost());
                db.update("DELETE FROM recap_job_allocations WHERE job_id=?", job.id);
            }
        });
    }

    Optional<String> pendingExport(long owner) {
        return db.query("SELECT export_id FROM recap_jobs WHERE owner=? AND stage='delivery'",
                (rs, i) -> rs.getString(1), owner).stream().findFirst();
    }

    void releaseUnsent(long owner, String export) {
        for (var job : entries("WHERE owner=? AND export_id=? AND stage IN ('queued','running')", owner, export)) {
            release(job);
        }
    }

    boolean discardScheduledDelivery(long owner, String export, String delivery) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            int cancelled = db.update("""
                    UPDATE scheduled_results SET status='failed',delivery_id=NULL,error_code='cancelled'
                    WHERE owner=? AND export_id=? AND offered=0
                      AND (status='preparing' OR (status='ready' AND delivery_id=?))
                    """, owner, export, delivery);
            if (cancelled == 0) return false;
            for (Entry job : entries("WHERE owner=? AND export_id=? AND stage='delivery'", owner, export)) {
                if (db.update("UPDATE recap_jobs SET stage='running' WHERE owner=? AND id=? AND stage='delivery'", owner, job.id) == 1) release(job);
            }
            vault.forgetRecap(owner, delivery);
            return true;
        }));
    }

    // Until the last Telegram fragment is acknowledged, retain both the encrypted answer and its hold.
    String checkpoint(Entry job, int tokens, int cached, int output, java.util.function.Supplier<String> save) {
        return tx.execute(status -> {
            String id = save.get();
            require(db.update("""
                    UPDATE recap_jobs SET stage='delivery',tokens=?,cached=?,output=?
                    WHERE id=? AND stage='running'
                    """, tokens, cached, output, job.id));
            return id;
        });
    }

    boolean delivered(long owner, String export, String delivery) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!vault.advanceDelivery(owner, delivery, null)) return false;
            var jobs = entries("WHERE owner=? AND export_id=? AND stage='delivery'", owner, export);
            if (jobs.isEmpty()) return true;
            Entry job = jobs.getFirst();
            int held = job.cost;
            int cost = RecapPasses.GOD.equals(job.order) ? 0 : FREE.equals(job.order) ? held : Math.min(held, db.queryForObject(
                    "SELECT tokens,cached FROM recap_jobs WHERE id=?",
                    (rs, i) -> points(rs.getInt(1), rs.getInt(2)), job.id));
            if (FREE.equals(job.order)) {
                db.update("UPDATE recap_free SET expires=unixepoch()+2592000 WHERE owner=? AND expires=0", job.owner);
                if (!job.question) db.update("""
                        INSERT INTO recap_bonus(owner,export_id,expires,remaining) VALUES(?,?,unixepoch()+300,2)
                        ON CONFLICT(owner,export_id) DO UPDATE SET expires=excluded.expires,remaining=2
                        """, job.owner, job.export);
            } else if (held > cost) {
                returnPaid(job, held - cost);
            }
            db.update("DELETE FROM recap_job_allocations WHERE job_id=?",job.id);
            if (!RecapPasses.GOD.equals(job.order)) require(db.update("""
                    INSERT INTO recap_usage(owner,kind,plan_id,delta,bytes,tokens,cached,output)
                    SELECT owner,?,plan_id,?,bytes,tokens,cached,output FROM recap_jobs WHERE id=?
                    """, job.bonus ? "bonus" : job.question ? "question" : "summary", -cost, job.id));
            require(db.update("DELETE FROM recap_jobs WHERE id=?", job.id));
            return true;
        }));
    }
}
