package com.tcleaner.bot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.tcleaner.ai.AiVault;
import java.time.Clock;
import java.util.UUID;

/** Persistence for Telegram Stars recurring billing and the owner's selected plan. */
@Service
class RecapSubscriptions {
    record Plan(String id, int price, int quota, int revision) { }
    record State(String plan, String charge, long expires, boolean cancelled, String pending, boolean changedPlan, int paidPrice) { }
    record Estimate(int amount,int points) { }
    private final JdbcTemplate db;
    private final Clock clock;
    private static final long TERM = 2_592_000;
    @org.springframework.beans.factory.annotation.Autowired
    RecapSubscriptions(JdbcTemplate db) { this(db, Clock.systemUTC()); }

    RecapSubscriptions(JdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    java.util.List<Plan> plans() {
        return db.query("SELECT id,price,quota,revision FROM recap_plans WHERE enabled=1 AND price>0 ORDER BY price,id",
                (rs,n)->new Plan(rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4)));
    }
    Plan plan(String id) {
        return db.query("SELECT id,price,quota,revision FROM recap_plans WHERE id=? AND enabled=1 AND price>0",
                (rs,n)->new Plan(rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4)),id)
                .stream().findFirst().orElse(null);
    }
    State state(long owner) {
        return db.query("""
                SELECT r.plan_id,r.charge,r.expires,r.cancelled,r.pending_plan,c.plan_id<>r.plan_id,
                       COALESCE((SELECT plan_price FROM recap_orders o WHERE o.owner=r.owner AND o.expires=r.expires
                           AND o.refunded=0 AND o.plan_id=r.plan_id LIMIT 1),p.price)
                FROM recap_recurring r LEFT JOIN recap_checkouts c ON c.first_charge=r.charge
                JOIN recap_plans p ON p.id=r.plan_id WHERE r.owner=? AND r.expires>unixepoch()
                """,
                (rs,n)->new State(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getInt(4)!=0,rs.getString(5),rs.getBoolean(6),rs.getInt(7)),owner)
                .stream().findFirst().orElse(null);
    }
    String checkout(long owner, Plan plan) {
        String payload = "rs." + UUID.randomUUID();
        int created = db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,plan_price)
                SELECT ?,?,id,price,quota,revision,price FROM recap_plans
                WHERE id=? AND revision=? AND enabled=1 AND price>0
                    AND (SELECT paused FROM recap_sales WHERE id=1)=0
                    AND NOT EXISTS(SELECT 1 FROM recap_orders WHERE owner=? AND refunded=0 AND expires>unixepoch())
                    AND NOT EXISTS(SELECT 1 FROM recap_recurring WHERE owner=? AND expires>unixepoch())
                    AND NOT EXISTS(SELECT 1 FROM recap_checkouts WHERE owner=? AND reserved_until>unixepoch())
                """, payload, owner, plan.id(), plan.revision(), owner, owner, owner);
        if (created != 1) throw new AiVault.Unavailable();
        return payload;
    }

    static Estimate quote(int priceDelta, int pointDelta, long seconds) {
        if (priceDelta <= 0 || pointDelta <= 0 || seconds <= 0 || seconds > TERM) throw new AiVault.Unavailable();
        return new Estimate((int) Math.ceilDiv(priceDelta * seconds, TERM), (int) (pointDelta * seconds / TERM));
    }

    private record Order(String id, long expires, int price, int quota) { }
    private record Upgrade(Order order, long seconds, Estimate estimate) { }

    private Upgrade upgradeSnapshot(long owner, Plan target) {
        State state = state(owner);
        if (state == null || target == null || state.plan().equals(target.id())) throw new AiVault.Unavailable();
        Order order = db.query("""
                SELECT id,expires,coalesce(plan_price,price),coalesce(plan_quota,quota)
                FROM recap_orders WHERE owner=? AND plan_id=? AND refunded=0 AND charge IS NOT NULL
                  AND expires>unixepoch() AND expires<=unixepoch()+2592000 ORDER BY expires LIMIT 1
                """, (rs, i) -> new Order(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)),
                owner, state.plan()).stream().findFirst().orElseThrow(AiVault.Unavailable::new);
        long seconds = order.expires() - clock.instant().getEpochSecond();
        int priceDelta = target.price() - order.price();
        int pointsDelta = target.quota() - order.quota();
        // Compare in millionths of a dollar. An edited catalog must not make an upgrade loss-making.
        if (priceDelta * 9945L < pointsDelta * 8448L) throw new AiVault.Unavailable();
        return new Upgrade(order, seconds, quote(priceDelta, pointsDelta, seconds));
    }

    Estimate previewUpgrade(long owner, Plan target) {
        return upgradeSnapshot(owner, target).estimate();
    }

    String upgrade(long owner, Plan target) {
        Upgrade snapshot = upgradeSnapshot(owner, target);
        if (snapshot.estimate().points() == 0) throw new AiVault.Unavailable();
        String payload = "rs." + UUID.randomUUID();
        int created = db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,purpose,
                        order_id,quota_delta,period_seconds,plan_price)
                SELECT ?,?,?,?,?,?,'upgrade',?,?,?,?
                WHERE (SELECT paused FROM recap_sales WHERE id=1)=0 AND NOT EXISTS(
                    SELECT 1 FROM recap_checkouts WHERE owner=? AND reserved_until>unixepoch())
                """, payload, owner, target.id(), snapshot.estimate().amount(), target.quota(), target.revision(),
                snapshot.order().id(), target.quota() - snapshot.order().quota(), snapshot.seconds(), target.price(), owner);
        if (created != 1) throw new AiVault.Unavailable();
        return payload;
    }

    Estimate estimate(long owner, String payload) {
        return db.query("""
                SELECT price,quota_delta*period_seconds/2592000 FROM recap_checkouts
                WHERE owner=? AND payload=? AND purpose='upgrade'
                """, (rs, i) -> new Estimate(rs.getInt(1), rs.getInt(2)), owner, payload)
                .stream().findFirst().orElseThrow(AiVault.Unavailable::new);
    }

    // A Telegram link can be opened from chat history. Invalidate drafts before re-enabling
    // the old contract, but preserve every authorized payment for delayed settlement.
    boolean prepareResume(long owner) {
        db.update("""
                DELETE FROM recap_checkouts WHERE owner=? AND purpose='upgrade' AND pre_checkout IS NULL
                """,owner);
        return Boolean.FALSE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM recap_checkouts WHERE owner=? AND purpose='upgrade'
                    AND reserved_until>unixepoch())
                """,Boolean.class,owner));
    }

    void setCancelled(long owner, boolean cancelled) {
        new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(status -> {
            db.update("UPDATE recap_recurring SET cancelled=?,notice_after=0,updated=unixepoch() WHERE owner=?",cancelled?1:0,owner);
            db.update("""
                    UPDATE recap_checkouts SET cancel_retry_at=NULL,
                        stop_after=CASE WHEN ? THEN stop_after END
                    WHERE first_charge=(SELECT charge FROM recap_recurring WHERE owner=?)
                    """,cancelled,owner);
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

    void renewalCancelled(RenewalCancellation cancellation) {
        new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(status -> {
            db.update("""
                    UPDATE recap_recurring SET cancelled=1,notice_after=0,updated=unixepoch()
                    WHERE owner=? AND charge=?
                    """, cancellation.owner(), cancellation.charge());
            db.update("""
                    UPDATE recap_checkouts SET cancel_retry_at=NULL WHERE owner=? AND first_charge=?
                    """, cancellation.owner(), cancellation.charge());
        });
    }

    boolean scheduleDowngrade(long owner, String target) {
        Plan plan=plan(target); State active=state(owner);
        if(plan==null||active==null||plan.price()>=active.paidPrice()) return false;
        return setPending(owner,target);
    }
    boolean setPending(long owner,String target) {
        return db.update("UPDATE recap_recurring SET pending_plan=?,notice_after=0,updated=unixepoch() WHERE owner=? AND expires>unixepoch()",
                target,owner)==1;
    }
    void clearPending(long owner) { db.update("UPDATE recap_recurring SET pending_plan=NULL,updated=unixepoch() WHERE owner=?",owner); }
}
