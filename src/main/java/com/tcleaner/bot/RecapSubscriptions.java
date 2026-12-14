package com.tcleaner.bot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.UUID;

/** Persistence for Telegram Stars recurring billing and the owner's selected plan. */
@Service
class RecapSubscriptions {
    record Plan(String id, int price, int quota, int revision) { }
    record State(String plan, String charge, long expires, boolean cancelled, String pending) { }
    record Estimate(int amount,int points) { }
    private final JdbcTemplate db;
    RecapSubscriptions(JdbcTemplate db) { this.db = db; }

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
        return db.query("SELECT plan_id,charge,expires,cancelled,pending_plan FROM recap_recurring WHERE owner=? AND expires>unixepoch()",
                (rs,n)->new State(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getInt(4)!=0,rs.getString(5)),owner)
                .stream().findFirst().orElse(null);
    }
    String checkout(long owner, Plan plan) {
        if (Boolean.FALSE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)",Boolean.class)))
            throw new com.tcleaner.ai.AiVault.Unavailable();
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_orders WHERE owner=? AND refunded=0 AND expires>unixepoch()) OR EXISTS(SELECT 1 FROM recap_recurring WHERE owner=? AND expires>unixepoch())",Boolean.class,owner,owner))
                || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_checkouts WHERE owner=? AND created>unixepoch()-1800)",Boolean.class,owner)))
            throw new com.tcleaner.ai.AiVault.Unavailable();
        String payload="rs."+UUID.randomUUID();
        db.update("INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,plan_price) VALUES(?,?,?,?,?,?,?)",
                payload,owner,plan.id(),plan.price(),plan.quota(),plan.revision(),plan.price());
        return payload;
    }
    static Estimate quote(int priceDelta,int pointDelta,long remainingSeconds) {
        if(priceDelta<=0||pointDelta<0||remainingSeconds<=0) throw new com.tcleaner.ai.AiVault.Unavailable();
        int amount=(int)(((long)priceDelta*remainingSeconds+2591999)/2592000);
        int points=(int)((long)pointDelta*remainingSeconds/2592000);
        return new Estimate(amount,points);
    }
    private Object[] upgradeSnapshot(long owner,Plan target) {
        State state=state(owner); Plan current=state==null?null:plan(state.plan());
        if(state==null||current==null||target==null||target.id().equals(current.id()))
            throw new com.tcleaner.ai.AiVault.Unavailable();
        var order=db.query("SELECT id,expires,COALESCE(plan_price,price),COALESCE(plan_quota,quota) FROM recap_orders WHERE owner=? AND plan_id=? AND refunded=0 AND expires>unixepoch() ORDER BY expires DESC LIMIT 1",
                (rs,n)->new Object[]{rs.getString(1),rs.getLong(2),rs.getInt(3),rs.getInt(4)},owner,current.id()).stream().findFirst()
                .orElseThrow(com.tcleaner.ai.AiVault.Unavailable::new);
        long seconds=Math.max(0,((Long)order[1])-System.currentTimeMillis()/1000);
        Estimate estimate=quote(target.price()-(Integer)order[2],target.quota()-(Integer)order[3],seconds);
        return new Object[]{order[0],seconds,estimate};
    }
    Estimate previewUpgrade(long owner,Plan target) {
        return (Estimate)upgradeSnapshot(owner,target)[2];
    }
    String upgrade(long owner, Plan target) {
        Object[] snapshot=upgradeSnapshot(owner,target);
        Estimate estimate=(Estimate)snapshot[2];
        if(estimate.points()==0) throw new com.tcleaner.ai.AiVault.Unavailable();
        String payload="rs."+UUID.randomUUID();
        db.update("INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,purpose,order_id,quota_delta,period_seconds,plan_price) VALUES(?,?,?,?,?,?,'upgrade',?,?,?,?)",
                payload,owner,target.id(),estimate.amount(),target.quota(),target.revision(),snapshot[0],target.quota()-((Integer)db.queryForObject("SELECT COALESCE(plan_quota,quota) FROM recap_orders WHERE id=?",Integer.class,snapshot[0])),snapshot[1],target.price());
        return payload;
    }
    Estimate estimate(long owner,String payload) {
        return db.query("SELECT price,quota_delta,period_seconds FROM recap_checkouts WHERE owner=? AND payload=? AND purpose='upgrade'",
                (rs,n)->new Estimate(rs.getInt(1),(int)Math.floor((long)rs.getInt(2)*rs.getInt(3)/2592000d)),owner,payload)
                .stream().findFirst().orElseThrow(com.tcleaner.ai.AiVault.Unavailable::new);
    }
    void removeUpgrade(long owner,String payload) {
        db.update("DELETE FROM recap_checkouts WHERE owner=? AND payload=? AND purpose='upgrade' AND pre_checkout IS NULL",owner,payload);
    }
    void setCancelled(long owner, boolean cancelled) {
        db.update("UPDATE recap_recurring SET cancelled=?,notice_after=0,updated=unixepoch() WHERE owner=?",cancelled?1:0,owner);
    }
    boolean scheduleDowngrade(long owner, String target) {
        Plan plan=plan(target); State active=state(owner);
        if(plan==null||active==null||plan.price()>=java.util.Optional.ofNullable(plan(active.plan())).map(Plan::price).orElse(Integer.MAX_VALUE)) return false;
        return setPending(owner,target);
    }
    boolean setPending(long owner,String target) {
        return db.update("UPDATE recap_recurring SET pending_plan=?,notice_after=0,updated=unixepoch() WHERE owner=? AND expires>unixepoch()",
                target,owner)==1;
    }
    void clearPending(long owner) { db.update("UPDATE recap_recurring SET pending_plan=NULL,updated=unixepoch() WHERE owner=?",owner); }
}
