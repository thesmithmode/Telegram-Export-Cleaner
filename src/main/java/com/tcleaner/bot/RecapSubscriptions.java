package com.tcleaner.bot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.tcleaner.ai.AiVault;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Persistence for Telegram Stars recurring billing and the owner's selected plan. */
@Service
class RecapSubscriptions {
    record Plan(String id, int price, int quota, int revision, int quotaDelta, int scheduleLimit) {
        Plan(String id, int price, int quota, int revision, int quotaDelta) {
            this(id, price, quota, revision, quotaDelta, 1);
        }
        Plan(String id, int price, int quota, int revision) {
            this(id, price, quota, revision, 0);
        }
        int offeredQuota() { return quota + quotaDelta; }
    }
    record State(String plan, String charge, long expires, boolean cancelled, String pending, boolean changedPlan, int paidPrice, long updated) {
        boolean renewalImminent() {
            return !cancelled && expires <= java.time.Instant.now().getEpochSecond() + RENEWAL_GUARD_MINUTES * 60;
        }
    }

    static final int RENEWAL_GUARD_MINUTES = 15;
    // Both generation and outstanding delivery can still return held credits.
    private static final String NO_HOLD_FOR = """
            NOT EXISTS(SELECT 1 FROM recap_jobs j WHERE j.owner=%s
                       AND j.stage IN ('running','delivery') AND j.bonus=0)
            """;
    static final String REPLACEMENT_SAFE = "(r.cancelled=1 OR r.expires>unixepoch()+"
            + RENEWAL_GUARD_MINUTES * 60 + ") AND " + NO_HOLD_FOR.formatted("r.owner");
    // Include prepaid periods even when they are not yet visible in the balance.
    private static final String NO_CREDIT_FOR = """
            NOT EXISTS(SELECT 1 FROM recap_orders b WHERE b.owner=%s
                AND b.refunded=0 AND b.charge IS NOT NULL AND b.plan_id IS NOT NULL
                AND b.expires>unixepoch() AND b.remaining>0)
            """;
    static final String EXHAUSTED = "o.remaining=0 AND " + NO_CREDIT_FOR.formatted("r.owner");
    record Estimate(int amount,int points) { }
    private final JdbcTemplate db;
    RecapSubscriptions(JdbcTemplate db) { this.db = db; }

    private static final String CATALOG = """
            SELECT p.id,p.price,p.quota,p.revision,COALESCE(o.quota-p.quota,0),p.schedule_limit
            FROM recap_plans p LEFT JOIN recap_overrides o ON o.owner=? AND o.plan_id=p.id
            WHERE p.enabled=1 AND p.price>0
            """;
    private static final org.springframework.jdbc.core.RowMapper<Plan> PLAN =
            (rs,n) -> new Plan(rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getInt(5),rs.getInt(6));

    java.util.List<Plan> plans() { return plans(null); }
    java.util.List<Plan> plans(Long owner) {
        return db.query(CATALOG + "AND EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0) ORDER BY p.price,p.id",
                PLAN, owner);
    }
    Plan plan(String id) { return plan(null, id); }
    Plan plan(Long owner, String id) {
        return db.query(CATALOG + "AND p.id=?", PLAN, owner, id).stream().findFirst().orElse(null);
    }
    State state(long owner) {
        return db.query("""
                SELECT r.plan_id,r.charge,r.expires,r.cancelled,r.pending_plan,c.plan_id<>r.plan_id,
                       COALESCE((SELECT plan_price FROM recap_orders o WHERE o.owner=r.owner AND o.expires=r.expires
                           AND o.refunded=0 AND o.plan_id=r.plan_id AND (o.contract_charge IS NULL OR o.contract_charge=r.charge) LIMIT 1),p.price),r.updated
                FROM recap_recurring r LEFT JOIN recap_checkouts c ON c.first_charge=r.charge
                JOIN recap_plans p ON p.id=r.plan_id WHERE r.owner=? AND r.expires>unixepoch()
                """,
                (rs,n)->new State(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getInt(4)!=0,rs.getString(5),rs.getBoolean(6),rs.getInt(7),rs.getLong(8)),owner)
                .stream().findFirst().orElse(null);
    }
    record Balance(long remaining, long quota, long activeUntil, boolean exhausted, boolean held,
                   List<RecapPasses.Bucket> previous) {
        boolean canReplace(State state) {
            return !held && activeUntil == state.expires() && !state.renewalImminent();
        }
    }

    // Bind the owner directly so SQLite evaluates both subqueries once per statement.
    private static final String BALANCE = """
                SELECT o.remaining,o.quota,o.expires,
                       o.plan_id=r.plan_id AND (
                           (o.expires=r.expires AND (o.contract_charge IS NULL OR o.contract_charge=r.charge))
                           OR (r.expires>unixepoch()+2592000 AND o.contract_charge=r.charge)
                       ) AS current_order,
                       o.expires=r.expires AND o.remaining=0 AND (%s) AS exhausted, NOT (%s) AS held
                FROM recap_orders o JOIN recap_recurring r ON r.owner=o.owner
                WHERE o.owner=? AND o.refunded=0 AND o.charge IS NOT NULL AND o.plan_id IS NOT NULL
                  AND o.expires>unixepoch() AND o.expires<=unixepoch()+2592000
                ORDER BY o.expires,o.id
                """.formatted(NO_CREDIT_FOR.formatted("?"), NO_HOLD_FOR.formatted("?"));

    // Only the current order defines the plan quota. Earlier purchases retain their own expiry.
    Balance balance(long owner) {
        return db.query(BALANCE, rs -> {
            long remaining = 0, quota = 0, activeUntil = 0;
            boolean exhausted = false, held = false;
            var previous = new ArrayList<RecapPasses.Bucket>();
            while (rs.next()) {
                if (rs.getBoolean("current_order")) {
                    remaining += rs.getLong("remaining");
                    quota += rs.getLong("quota");
                    activeUntil = rs.getLong("expires");
                    exhausted = rs.getBoolean("exhausted");
                    held = rs.getBoolean("held");
                } else if (rs.getInt("remaining") > 0) {
                    previous.add(new RecapPasses.Bucket(rs.getLong("expires"), rs.getInt("remaining")));
                }
            }
            return new Balance(remaining, quota, activeUntil, exhausted && !held, held, List.copyOf(previous));
        }, owner, owner, owner);
    }

    // A refunded replacement leaves the exhausted, superseded period valid for exports.
    // Allow a fresh contract only after Telegram cancellations have been acknowledged.
    static String initialAllowed(String owner) {
        return """
                NOT EXISTS(SELECT 1 FROM recap_recurring WHERE owner=%1$s AND expires>unixepoch())
                AND NOT EXISTS(SELECT 1 FROM recap_orders o WHERE o.owner=%1$s AND o.refunded=0
                    AND o.expires>unixepoch() AND (
                        o.remaining<>0 OR o.plan_id IS NULL
                        OR NOT EXISTS(SELECT 1 FROM recap_checkouts c WHERE c.owner=o.owner
                            AND c.first_charge=o.contract_charge AND c.stop_after IS NOT NULL)
                        OR EXISTS(SELECT 1 FROM recap_checkouts pending WHERE pending.owner=o.owner
                            AND pending.cancel_retry_at IS NOT NULL)
                        OR NOT (%2$s)))
                """.formatted(owner, NO_HOLD_FOR.formatted("o.owner"));
    }

    boolean exhaustedAfterRefund(long owner) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM recap_orders o WHERE o.owner=buyer AND o.refunded=0
                    AND o.expires>unixepoch() AND o.remaining=0 AND o.plan_id IS NOT NULL)
                    AND %s FROM (SELECT ? AS buyer)
                """.formatted(initialAllowed("buyer")), Boolean.class, owner));
    }

    String checkout(long owner, Plan plan) {
        String payload = "rs." + UUID.randomUUID();
        int created = db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,plan_price,quota_delta,schedule_limit)
                SELECT ?,buyer,id,price,quota,revision,price,?,schedule_limit FROM recap_plans CROSS JOIN (SELECT ? AS buyer)
                WHERE id=? AND revision=? AND enabled=1 AND price>0 AND price=? AND quota=? AND schedule_limit=?
                    AND (SELECT paused FROM recap_sales WHERE id=1)=0
                    AND %s
                    AND NOT EXISTS(SELECT 1 FROM recap_checkouts WHERE owner=buyer AND reserved_until>unixepoch())
                """.formatted(initialAllowed("buyer")), payload, plan.quotaDelta(),
                owner, plan.id(), plan.revision(), plan.price(), plan.quota(), plan.scheduleLimit());
        if (created != 1) throw new AiVault.Unavailable();
        return payload;
    }

    Estimate previewUpgrade(long owner, Plan target) {
        return previewUpgrade(owner, state(owner), target);
    }

    Estimate previewUpgrade(long owner, State current, Plan target) {
        if (current == null || target == null || current.plan().equals(target.id())
                || target.price() <= current.paidPrice() || !target.equals(plan(owner, target.id()))) {
            throw new AiVault.Unavailable();
        }
        return new Estimate(target.price(), target.offeredQuota());
    }

    String upgrade(long owner, Plan target) {
        return upgrade(owner, target, state(owner));
    }

    String upgrade(long owner, Plan target, State active) {
        previewUpgrade(owner, active, target);
        return replace(owner, target, active, false);
    }

    String restart(long owner, Plan target, State active) {
        return replace(owner, target, active, true);
    }

    private String replace(long owner, Plan target, State active, boolean restart) {
        String payload = (restart ? "rs.refresh." : "rs.") + UUID.randomUUID();
        int created = db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,plan_price,order_id,replaces_charge,quota_delta,schedule_limit)
                SELECT ?,r.owner,?,?,?,?,?,o.id,r.charge,?,?
                FROM recap_recurring r JOIN recap_orders o ON o.owner=r.owner AND r.expires=o.expires
                  AND o.plan_id=r.plan_id AND o.refunded=0 AND o.charge IS NOT NULL
                  AND (o.contract_charge IS NULL OR o.contract_charge=r.charge)
                WHERE r.owner=? AND r.expires>unixepoch() AND r.expires<=unixepoch()+2592000
                  AND r.charge=? AND r.expires=? AND r.updated=? AND %s
                  AND EXISTS(SELECT 1 FROM recap_plans WHERE id=? AND enabled=1 AND revision=? AND price=? AND quota=? AND schedule_limit=?)
                  AND CASE WHEN ? THEN (%s) ELSE r.plan_id<>? AND COALESCE(o.plan_price,o.price)<? END
                  AND (SELECT paused FROM recap_sales WHERE id=1)=0 AND NOT EXISTS(
                    SELECT 1 FROM recap_checkouts WHERE owner=r.owner AND reserved_until>unixepoch())
                LIMIT 1
                """.formatted(REPLACEMENT_SAFE, EXHAUSTED), payload, target.id(), target.price(), target.quota(), target.revision(), target.price(), target.quotaDelta(), target.scheduleLimit(),
                owner, active.charge(), active.expires(), active.updated(), target.id(), target.revision(), target.price(), target.quota(), target.scheduleLimit(),
                restart, target.id(), target.price());
        if (created != 1) throw new AiVault.Unavailable();
        return payload;
    }

    // A Telegram link can be opened from chat history. Invalidate drafts before re-enabling
    // the old contract, but preserve every authorized payment for delayed settlement.
    boolean prepareResume(long owner, String charge) {
        db.update("""
                DELETE FROM recap_checkouts WHERE owner=? AND (purpose='upgrade' OR replaces_charge=?)
                  AND pre_checkout IS NULL
                  AND EXISTS(SELECT 1 FROM recap_recurring WHERE owner=? AND charge=?)
                """, owner, charge, owner, charge);
        return Boolean.FALSE.equals(db.queryForObject("""
                SELECT NOT EXISTS(SELECT 1 FROM recap_recurring WHERE owner=? AND charge=?)
                    OR EXISTS(SELECT 1 FROM recap_checkouts WHERE owner=? AND (purpose='upgrade' OR replaces_charge=?)
                        AND reserved_until>unixepoch())
                """, Boolean.class, owner, charge, owner, charge));
    }

    boolean setCancelled(long owner, String charge, boolean cancelled) {
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
            boolean current = db.update("""
                    -- Keep menu versions distinct even for cancel and resume in the same second.
                    UPDATE recap_recurring SET cancelled=?,notice_after=0,updated=MAX(updated+1,unixepoch()),
                        pending_plan=CASE WHEN ? THEN pending_plan END
                    WHERE owner=? AND charge=?
                      AND (? OR NOT EXISTS(SELECT 1 FROM recap_checkouts
                          WHERE first_charge=? AND plan_id<>recap_recurring.plan_id))
                    """, cancelled, cancelled, owner, charge, cancelled, charge) == 1;
            if (cancelled || current) {
                db.update("""
                        UPDATE recap_checkouts SET cancel_retry_at=NULL,
                            stop_after=CASE WHEN ? THEN stop_after END
                        WHERE owner=? AND first_charge=?
                        """, cancelled, owner, charge);
            } else {
                // A full or legacy prorated upgrade settled while Telegram resumed the old renewal.
                db.update("""
                        UPDATE recap_checkouts SET cancel_retry_at=unixepoch()
                        WHERE owner=? AND first_charge=? AND stop_after IS NOT NULL
                        """, owner, charge);
            }
            return current;
        });
    }

    record RenewalCancellation(long owner, String charge) {}

    java.util.List<RenewalCancellation> claimRenewalCancellations() {
        return db.query("""
                UPDATE recap_checkouts SET cancel_retry_at=unixepoch()+60
                WHERE payload IN (SELECT payload FROM recap_checkouts WHERE cancel_retry_at<=unixepoch()
                    ORDER BY cancel_retry_at,payload LIMIT 5)
                RETURNING owner,first_charge
                """, (rs, row) -> new RenewalCancellation(rs.getLong(1),rs.getString(2)));
    }

    void deferCancellation(RenewalCancellation cancellation, int seconds) {
        db.update("""
                UPDATE recap_checkouts SET cancel_retry_at=MAX(cancel_retry_at,unixepoch()+?)
                WHERE owner=? AND first_charge=? AND cancel_retry_at IS NOT NULL
                """, seconds, cancellation.owner(), cancellation.charge());
    }

    void renewalCancelled(RenewalCancellation cancellation) {
        setCancelled(cancellation.owner(), cancellation.charge(), true);
    }

    boolean scheduleDowngrade(long owner, State active, String target) {
        Plan plan = plan(target);
        return plan != null && scheduleDowngrade(owner, active, target, plan.revision());
    }

    boolean scheduleDowngrade(long owner, State active, String target, int revision) {
        if (active == null) return false;
        return db.update("""
                UPDATE recap_recurring SET pending_plan=?,notice_after=0,updated=MAX(updated+1,unixepoch())
                WHERE owner=? AND charge=? AND expires=? AND updated=? AND expires>unixepoch()
                  AND EXISTS(SELECT 1 FROM recap_plans WHERE id=? AND enabled=1
                      AND revision=? AND price>0 AND price<?)
                """, target, owner, active.charge(), active.expires(), active.updated(),
                target, revision, active.paidPrice()) == 1;
    }
    void clearPending(long owner, String charge, String target) {
        db.update("""
                UPDATE recap_recurring SET pending_plan=NULL,updated=MAX(updated+1,unixepoch())
                WHERE owner=? AND charge=? AND pending_plan=?
                """, owner, charge, target);
    }
}
