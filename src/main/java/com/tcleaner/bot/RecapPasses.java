package com.tcleaner.bot;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.ai.RecapRouter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/** An order is also the entitlement. Only a settled Telegram charge can activate it. */
@Service
class RecapPasses {
    record Pass(String id, long expires, int remaining, int maxBytes) { }
    private final JdbcTemplate db;
    private final AiVault vault;
    private final RecapRouter router;
    final int price, quota, kb;
    final String terms, support;
    private final boolean subscriptionConfigured;

    RecapPasses(JdbcTemplate db, AiVault vault, AiProviders providers, ObjectMapper json,
                @Value("${RECAP_STARS_CONFIG:}") String config) {
        this(db,vault,providers,json,config,"","","");
    }

    @org.springframework.beans.factory.annotation.Autowired
    RecapPasses(JdbcTemplate db, AiVault vault, AiProviders providers, ObjectMapper json,
                @Value("${RECAP_STARS_CONFIG:}") String config,
                @Value("${RECAP_OPENAI_API_KEY:}") String openAiKey,
                @Value("${RECAP_TERMS_URL:}") String subscriptionTerms,
                @Value("${RECAP_SUPPORT:}") String subscriptionSupport) {
        this.db = db;
        this.vault = vault;
        this.subscriptionConfigured = !openAiKey.isBlank() && !subscriptionTerms.isBlank()
                && !subscriptionSupport.isBlank();
        if (config.isBlank()) {
            router = null;
            price = quota = kb = 0;
            terms = subscriptionTerms;
            support = subscriptionSupport;
            return;
        }
        try {
            JsonNode node = json.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(config);
            price = exactInteger(node.path("price"));
            quota = exactInteger(node.path("quota"));
            kb = exactInteger(node.path("kb"));
            terms = subscriptionTerms.isBlank() ? node.path("terms").asText() : subscriptionTerms;
            support = subscriptionSupport.isBlank() ? node.path("support").asText() : subscriptionSupport;
            if (price < 1 || price > 10000 || quota < 1 || quota > 10000 || kb < 1 || kb > 128
                    || !RecapRouter.withinBudget(price, quota)
                    || !terms.matches("https://[^\\s]{4,200}") || !support.matches("@[A-Za-z0-9_]{5,32}")) {
                throw new IllegalArgumentException();
            }
            router = new RecapRouter(providers, node.path("routes"));
        } catch (Exception invalid) {
            // Jackson diagnostics may contain literal credentials.
            throw new IllegalArgumentException("Invalid RECAP_STARS_CONFIG");
        }
    }

    private static int exactInteger(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException();
        return value.intValue();
    }

    boolean enabled() { return vault != null && vault.enabled() && (router != null || subscriptionConfigured); }
    boolean recurringEnabled() { return vault != null && subscriptionConfigured && vault.enabled(); }
    String routes() { return router == null ? "" : router.disclosure(); }

    Optional<Pass> active(long user) {
        if (!enabled() && !recurringEnabled()) return Optional.empty();
        var paid = db.query("""
                SELECT id, expires, remaining, max_bytes FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND expires<=unixepoch()+2592000
                ORDER BY expires, id LIMIT 1
                """, (rs, i) -> new Pass(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)), user)
                .stream().findFirst();
        if (paid.isPresent()) return paid;
        if (!recurringEnabled()) return Optional.empty();
        return db.query("""
                SELECT 'grant:'||id, expires, remaining, 1048575 FROM recap_grants
                WHERE owner=? AND revoked=0 AND expires>unixepoch()
                ORDER BY expires,id LIMIT 1
                """, (rs, i) -> new Pass(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)), user)
                .stream().findFirst();
    }

    Optional<String> queuedUntil(long user) {
        return db.query("""
                SELECT strftime('%Y-%m-%d %H:%M',expires,'unixepoch') FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()+2592000
                ORDER BY expires DESC LIMIT 1
                """, (rs, i) -> rs.getString(1), user).stream().findFirst();
    }

    boolean salesOpen() {
        return router != null && vault.enabled() && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)", Boolean.class));
    }

    // Only the billing screen issues invoices. Limit Telegram sends across
    // restarts as well as duplicate callbacks within a single polling batch.
    Optional<String> invoiceOrder(long user) {
        if (recurringEnabled()) return Optional.empty();
        return Optional.ofNullable(order(user, 60));
    }

    String order(long user) {
        return order(user, 0);
    }

    private String order(long user, int cooldown) {
        if (router == null || !enabled() || active(user).isPresent()) throw new AiVault.Unavailable();
        String id = UUID.randomUUID() + "." + offerToken(user, this);
        db.update("DELETE FROM recap_orders WHERE owner=? AND checkout IS NULL AND created<unixepoch()-1800", user);
        if (db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,admin_ref)
                SELECT ?,?,?,?,?,unixepoch(),?,lower(hex(randomblob(16)))
                WHERE (SELECT paused FROM recap_sales WHERE id=1)=0
                  AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE owner=? AND created>unixepoch()-?)
                  AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE owner=? AND expires>unixepoch() AND refunded=0)
                """, id, user, price, quota, kb * 1024, quota, user, cooldown, user) != 1) {
            if (cooldown > 0) return null;
            throw new AiVault.Unavailable();
        }
        return id;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3_600_000, initialDelay = 3_600_000)
    void purgeExpiredDrafts() {
        db.update("DELETE FROM recap_orders WHERE checkout IS NULL AND created<unixepoch()-1800");
        db.update("DELETE FROM recap_free_day WHERE day<unixepoch()/86400-1");
    }

    // Bind both the button and the invoice to the disclosed offer, without
    // including secrets. Rotating a key for the same route preserves consent.
    static String offerToken(long user, RecapPasses offerDetails) {
        String offer = user + ":" + offerDetails.price + ":" + offerDetails.quota + ":" + offerDetails.kb + ":"
                + offerDetails.routes() + ":" + offerDetails.terms + ":" + offerDetails.support;
        return UUID.nameUUIDFromBytes(offer.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    boolean approve(long user, String id, String query, String currency, int amount) {
        return router != null && enabled() && "XTR".equals(currency) && amount == price
                && id != null && id.endsWith("." + offerToken(user, this)) && db.update("""
                UPDATE recap_orders SET checkout=?, reserved_until=unixepoch()+900
                WHERE owner=? AND id=? AND price=? AND quota=? AND max_bytes=? AND charge IS NULL
                AND (SELECT paused FROM recap_sales WHERE id=1)=0
                AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE checkout=? AND id<>?)
                AND created>unixepoch()-1800 AND (checkout IS NULL OR checkout=?)
                AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE owner=? AND id<>? AND refunded=0
                    AND (expires>unixepoch() OR (charge IS NULL AND reserved_until>unixepoch())))
                """, query, user, id, amount, quota, kb * 1024, query, id, query, user, id) == 1;
    }

    boolean record(long user, String id, String currency, int amount, String charge, boolean refund) {
        if (!"XTR".equals(currency) || charge == null || charge.isBlank()) return false;
        if (refund) return refund(user, id, amount, charge,false);
        if (router == null) return false;
        // An approved checkout can settle after its reservation has elapsed and
        // another checkout has settled. Append atomically in receipt order. Each
        // order owns its own quota for [expires - 30 days, expires).
        return db.update("""
                UPDATE recap_orders SET charge=?, expires=2592000+COALESCE((
                    SELECT MAX(expires) FROM recap_orders
                    WHERE owner=? AND refunded=0 AND charge IS NOT NULL AND expires>unixepoch()
                ),unixepoch())
                WHERE owner=? AND id=? AND price=? AND checkout IS NOT NULL AND refunded=0
                AND charge IS NULL AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=?)
                """, charge, user, user, id, amount, charge) == 1;
    }

    boolean approveSubscription(long user,String payload,String query,String currency,int amount) {
        return recurringEnabled() && "XTR".equals(currency) && query!=null && db.update("""
                UPDATE recap_checkouts SET pre_checkout=?,reserved_until=unixepoch()+900
                WHERE payload=? AND owner=? AND price=? AND purpose IN ('subscription','upgrade') AND created>unixepoch()-1800
                  AND (pre_checkout IS NULL OR pre_checkout=?) AND EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)
                """,query,payload,user,amount,query)==1;
    }

    boolean recordSubscription(long user,String payload,String currency,int amount,String charge,Integer expiration,
                               boolean recurring,boolean firstRecurring) {
        if (!"XTR".equals(currency)||charge==null||charge.isBlank()||!recurring||expiration==null) return false;
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
            var checkout=db.query("SELECT plan_id,price,quota,revision,plan_price FROM recap_checkouts WHERE payload=? AND owner=? AND purpose='subscription'",
                    (rs,n)->new Object[]{rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getInt(5)},payload,user)
                    .stream().findFirst();
            if(checkout.isEmpty()||((Integer)checkout.get()[1])!=amount) return false;
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_refunds WHERE charge=?)",Boolean.class,charge))) return false;
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_orders WHERE charge=?)",Boolean.class,charge))) return false;
            String plan=(String)checkout.get()[0]; int quota=((Integer)checkout.get()[2]);
            boolean approved=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_checkouts WHERE payload=? AND owner=? AND pre_checkout IS NOT NULL)",Boolean.class,payload,user));
            boolean hasSubscription=Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_recurring WHERE owner=?)",Boolean.class,user));
            if(firstRecurring ? !approved : !hasSubscription) return false;
            int override=db.queryForObject("SELECT COALESCE((SELECT quota FROM recap_overrides WHERE owner=? AND plan_id=?),?)",Integer.class,user,plan,quota);
            String id="sub."+UUID.randomUUID();
            if(db.update("""
                    INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,admin_ref,charge,expires,plan_id,plan_price,plan_quota)
                    VALUES(?,?,?,?,?,unixepoch(),?,?,?, ?,?,?,?)
                    """,id,user,amount,override,1048575,override,UUID.randomUUID().toString().replace("-",""),charge,expiration,plan,(Integer)checkout.get()[4],quota)!=1) return false;
            db.update("""
                    INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan,revision,notice_after)
                    VALUES(?,?,?,?,0,NULL,?,0) ON CONFLICT(owner) DO UPDATE SET
                    plan_id=CASE WHEN ?=1 THEN excluded.plan_id ELSE recap_recurring.plan_id END,
                    charge=CASE WHEN ?=1 THEN excluded.charge ELSE recap_recurring.charge END,
                    expires=MAX(recap_recurring.expires,excluded.expires),
                    cancelled=CASE WHEN ?=1 THEN 0 ELSE recap_recurring.cancelled END,
                    pending_plan=CASE WHEN ?=1 THEN NULL ELSE recap_recurring.pending_plan END,
                    revision=CASE WHEN ?=1 THEN excluded.revision ELSE recap_recurring.revision END,notice_after=0,updated=unixepoch()
                    """,user,plan,charge,expiration,(Integer)checkout.get()[3],firstRecurring?1:0,
                    firstRecurring?1:0,firstRecurring?1:0,firstRecurring?1:0,firstRecurring?1:0);
            return true;
        });
    }

    boolean recordUpgrade(long user,String payload,String currency,int amount,String charge) {
        if(!"XTR".equals(currency)||charge==null||charge.isBlank()) return false;
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
            var check=db.query("SELECT order_id,price,quota_delta,period_seconds,plan_id,plan_price,quota FROM recap_checkouts WHERE payload=? AND owner=? AND purpose='upgrade' AND pre_checkout IS NOT NULL",
                    (rs,n)->new Object[]{rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getString(5),rs.getInt(6),rs.getInt(7)},payload,user).stream().findFirst();
            if(check.isEmpty()||((Integer)check.get()[1])!=amount
                    || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_refunds WHERE charge=?)",Boolean.class,charge))
                    || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_orders WHERE charge=?) OR EXISTS(SELECT 1 FROM recap_adjustments WHERE charge=?)",Boolean.class,charge,charge))) return false;
            String order=(String)check.get()[0],targetPlan=(String)check.get()[4]; int delta=(int)Math.floor((long)((Integer)check.get()[2])*(Integer)check.get()[3]/2592000d);
            var prior=db.queryForObject("SELECT expires,plan_id,COALESCE(plan_price,price),COALESCE(plan_quota,quota) FROM recap_orders WHERE id=?",
                    (rs,n)->new Object[]{rs.getLong(1),rs.getString(2),rs.getInt(3),rs.getInt(4)},order);
            String oldPlan=(String)prior[1];
            if(db.update("UPDATE recap_orders SET quota=quota+?,remaining=remaining+?,plan_id=?,plan_price=?,plan_quota=? WHERE id=? AND owner=? AND refunded=0 AND expires>unixepoch()",
                    delta,delta,targetPlan,(Integer)check.get()[5],(Integer)check.get()[6],order,user)!=1) return false;
            if(db.update("INSERT INTO recap_adjustments(charge,payload,owner,order_id,price,quota_delta,remaining_delta,old_plan_id,old_plan_price,old_plan_quota,plan_id,expires) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    charge,payload,user,order,amount,delta,delta,oldPlan,prior[2],prior[3],targetPlan,prior[0])!=1) return false;
            db.update("UPDATE recap_recurring SET plan_id=?,pending_plan=?,notice_after=0,updated=unixepoch() WHERE owner=?",targetPlan,targetPlan,user);
            db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason) VALUES(?,'upgrade',?,?,'bot','prorated Stars upgrade')",user,targetPlan,delta);
            return true;
        });
    }

    boolean refundSubscription(long user,String payload,String currency,int amount,String charge) {
        if (!"XTR".equals(currency)||charge==null||charge.isBlank()) return false;
        var order=db.query("SELECT id,refunded FROM recap_orders WHERE owner=? AND charge=? AND price=? AND plan_id IS NOT NULL",
                (rs,n)->new Object[]{rs.getString(1),rs.getInt(2)},user,charge,amount).stream().findFirst();
        if(order.isPresent()) return ((Integer)order.get()[1])==0 && refund(user,(String)order.get()[0],amount,charge,true);
        var adjustment=db.query("SELECT order_id,quota_delta,remaining_delta,old_plan_id,old_plan_price,old_plan_quota,plan_id,refunded FROM recap_adjustments WHERE owner=? AND charge=? AND price=?",
                (rs,n)->new Object[]{rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getString(4),rs.getInt(5),rs.getInt(6),rs.getString(7),rs.getInt(8)},user,charge,amount).stream().findFirst();
        if(adjustment.isPresent()) {
            if((Integer)adjustment.get()[7]!=0) return false;
            return new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
                if(db.update("UPDATE recap_adjustments SET refunded=1 WHERE charge=? AND refunded=0",charge)!=1)return false;
                db.update("UPDATE recap_orders SET quota=MAX(0,quota-?),remaining=MAX(0,remaining-MIN(remaining,?)),plan_id=?,plan_price=?,plan_quota=? WHERE id=? AND owner=?",
                        adjustment.get()[1],adjustment.get()[2],adjustment.get()[3],adjustment.get()[4],adjustment.get()[5],adjustment.get()[0],user);
                db.update("UPDATE recap_recurring SET plan_id=?,pending_plan=NULL,notice_after=0,updated=unixepoch() WHERE owner=?",
                        adjustment.get()[3],user);
                db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason) VALUES(?,'upgrade_refund',?,-?,'bot','Stars refund')",
                        user,adjustment.get()[6],adjustment.get()[2]);
                return true;
            });
        }
        if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_refunds WHERE charge=?)",Boolean.class,charge))) return false;
        return db.update("INSERT OR IGNORE INTO recap_refunds(charge,owner,payload,price) SELECT ?,?,?,? WHERE EXISTS(SELECT 1 FROM recap_checkouts WHERE payload=? AND owner=? AND price=?)",
                charge,user,payload,amount,payload,user,amount)==1;
    }

    private boolean refund(long user, String id, int amount, String charge) { return refund(user,id,amount,charge,false); }
    private boolean refund(long user, String id, int amount, String charge, boolean subscription) {
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
        return transaction.execute(status -> {
            // Claim the refund before reading the schedule, under the SQLite
            // writer lock. Refund-before-payment creates no time to remove.
            String source = subscription ? "plan_id IS NOT NULL" : "checkout IS NOT NULL";
            if (db.update("""
                    UPDATE recap_orders SET charge=?, refunded=1, expires=COALESCE(expires,unixepoch())
                    WHERE owner=? AND id=? AND price=? AND %s AND refunded=0
                      AND (charge IS NULL OR charge=?)
                      AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=? AND id<>?)
                    """.formatted(source), charge, user, id, amount, charge, charge, id) != 1) return false;

            // Remove only the unused part of this period. A future period
            // contributes exactly 30 days, an expired one contributes nothing.
            // Invalidate any reminder lease tied to the previous end date.
            db.update("""
                    UPDATE recap_orders AS later
                    SET expires=later.expires-MIN(2592000, removed.expires-unixepoch()), reminder=0
                    FROM recap_orders AS removed
                    WHERE removed.id=? AND removed.expires>unixepoch()
                      AND later.owner=removed.owner AND later.charge IS NOT NULL AND later.refunded=0
                      AND later.expires>removed.expires
                    """, id);
            return true;
        });
    }

    static final class Exhausted extends RuntimeException { }

    String generate(long user, String id, String instruction, String export, Runnable check) {
        check.run();
        RecapRouter.checkSize(instruction, export);
        int bytes = export.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (!enabled() || db.update("""
                UPDATE recap_orders SET remaining=remaining-1,
                  paid_today=CASE WHEN paid_day=unixepoch()/86400 THEN paid_today+1 ELSE 1 END,
                  paid_day=unixepoch()/86400
                WHERE owner=? AND id=? AND remaining>0 AND refunded=0 AND charge IS NOT NULL
                  AND expires>unixepoch() AND expires<=unixepoch()+2592000 AND max_bytes>=?
                """, user, id, bytes) != 1) throw new Exhausted();
        return router.generate(instruction, export, check);
    }

    static final String FREE = "daily";
    String disclosure(String id) { return FREE.equals(id) ? router.freeDisclosure() : routes(); }

    Optional<Pass> access(long user) {
        var paid = active(user);
        if (paid.isPresent() || !enabled() || !router.hasFree()) return paid;
        int used = db.queryForObject("""
                SELECT COALESCE((SELECT used FROM recap_free_day WHERE owner=? AND day=unixepoch()/86400),0)
                """, Integer.class, user);
        return Optional.of(new Pass(FREE, 0, 3 - used, Math.min(64, kb) * 1024));
    }

    String generateFree(long user, String instruction, String export, Runnable check) {
        check.run();
        if (!enabled() || !router.hasFree()
                || export.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > Math.min(64, kb) * 1024
                || db.update("""
                INSERT INTO recap_free_day(owner,day,used)
                SELECT ?,unixepoch()/86400,1 WHERE NOT EXISTS (
                    SELECT 1 FROM recap_orders WHERE owner=? AND refunded=0 AND expires>unixepoch())
                ON CONFLICT(owner) DO UPDATE SET day=excluded.day,
                    used=CASE WHEN day<excluded.day THEN 1 ELSE used+1 END
                WHERE day<excluded.day OR (day=excluded.day AND used<3)
                """, user, user) != 1) throw new Exhausted();
        return router.generateFree(instruction, export, check);
    }
}
