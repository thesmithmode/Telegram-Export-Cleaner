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

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** An order is also the entitlement. Only a settled Telegram charge can activate it. */
@Service
class RecapPasses {
    record Bucket(long expires, int remaining) { }
    record Pass(String id, long expires, int remaining, int maxBytes, List<Bucket> buckets) {
        Pass(String id, long expires, int remaining, int maxBytes) {
            this(id, expires, remaining, maxBytes, List.of());
        }
    }
    private final JdbcTemplate db;
    private final AiVault vault;
    private final RecapRouter router;
    final int price, quota, kb;
    final String terms, support;
    private final boolean subscriptionConfigured, billingReady;

    RecapPasses(JdbcTemplate db, AiVault vault, AiProviders providers, ObjectMapper json,
                @Value("${RECAP_STARS_CONFIG:}") String config) {
        this(db,vault,providers,json,config,"",false,0);
    }

    @org.springframework.beans.factory.annotation.Autowired
    RecapPasses(JdbcTemplate db, AiVault vault, AiProviders providers, ObjectMapper json,
                @Value("${RECAP_STARS_CONFIG:}") String config,
                @Value("${RECAP_OPENAI_API_KEY:}") String openAiKey,
                @Value("${RECAP_BILLING_ENABLED:false}") boolean billingEnabled,
                @Value("${dashboard.auth.admin.telegram-id:0}") long adminId) {
        this.db = db;
        this.vault = vault;
        this.billingReady = billingEnabled && adminId > 0;
        this.subscriptionConfigured = !openAiKey.isBlank() && adminId > 0;
        if (config.isBlank()) {
            router = null;
            price = quota = kb = 0;
            terms = "";
            support = "";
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
            terms = node.path("terms").asText();
            support = node.path("support").asText();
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
    String routes() { return router == null ? "" : router.routeSignature(); }

    static final String GOD = "god";

    boolean god(long owner) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM god_mode WHERE owner=?)", Boolean.class, owner));
    }

    Optional<Pass> active(long user) {
        if (!enabled() && !recurringEnabled()) return Optional.empty();
        if (god(user)) return Optional.of(new Pass(GOD, 0, Integer.MAX_VALUE, AiVault.MAX_BYTES));
        var paid = activeOrder(user, !recurringEnabled());
        if (!recurringEnabled() || paid.filter(p -> p.buckets().isEmpty()).isPresent()) return paid;
        var gifts = db.query("""
                SELECT 'grant:'||id, expires, remaining, 1048575 FROM recap_grants
                WHERE owner=? AND quota>0 AND revoked=0 AND expires>unixepoch()
                ORDER BY expires,id
                """, (rs, i) -> new Pass(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)), user);
        if (gifts.isEmpty()) return paid;
        // Keep the paid identifier for renewals. A gift has no invoice or charge.
        var primary = paid.orElse(gifts.getLast());
        var buckets = new java.util.ArrayList<>(primary.buckets());
        gifts.forEach(g -> buckets.add(new Bucket(g.expires(), g.remaining())));
        buckets.sort(java.util.Comparator.comparingLong(Bucket::expires));
        return Optional.of(new Pass(primary.id(), primary.expires(), buckets.stream().mapToInt(Bucket::remaining).sum(),
                primary.maxBytes(), List.copyOf(buckets)));
    }

    Optional<Pass> activeLegacy(long user) {
        return enabled() && router != null ? activeOrder(user, true) : Optional.empty();
    }

    private Optional<Pass> activeOrder(long user, boolean legacyOnly) {
        var orders = db.query("""
                SELECT id, expires, remaining, max_bytes, plan_id FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND expires<=unixepoch()+2592000 AND (NOT ? OR plan_id IS NULL)
                ORDER BY expires,id
                """, (rs, i) -> new Pass(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4),
                        rs.getString(5) == null ? List.of() : List.of(new Bucket(rs.getLong(2), rs.getInt(3)))),
                user, legacyOnly);
        if (orders.isEmpty() || orders.getFirst().buckets().isEmpty()) return orders.stream().findFirst();
        var paid = orders.stream().filter(p -> !p.buckets().isEmpty()).toList();
        var latest = paid.getLast();
        return Optional.of(new Pass(latest.id(), latest.expires(), paid.stream().mapToInt(Pass::remaining).sum(),
                latest.maxBytes(), paid.stream().flatMap(p -> p.buckets().stream()).toList()));
    }

    Optional<String> queuedUntil(long user) {
        return db.query("""
                SELECT strftime('%Y-%m-%d %H:%M',expires,'unixepoch') FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()+2592000
                ORDER BY expires DESC LIMIT 1
                """, (rs, i) -> rs.getString(1), user).stream().findFirst();
    }

    boolean recurringSalesOpen() {
        return recurringEnabled() && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)
                   AND EXISTS(SELECT 1 FROM recap_plans WHERE enabled=1 AND price>0)
                """, Boolean.class));
    }

    boolean salesOpen() {
        return billingReady && !recurringEnabled() && router != null && vault.enabled() && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)", Boolean.class));
    }

    // Only the billing screen issues invoices. Limit Telegram sends across
    // restarts as well as duplicate callbacks within a single polling batch.
    Optional<String> invoiceOrder(long user) {
        if (!billingReady || recurringEnabled()) return Optional.empty();
        return Optional.ofNullable(order(user, 60));
    }

    String order(long user) {
        return order(user, 0);
    }

    private String order(long user, int cooldown) {
        if (router == null || !enabled() || active(user).isPresent()) throw new AiVault.Unavailable();
        String id = UUID.randomUUID() + "." + offerToken(user, this);
        db.update("DELETE FROM recap_orders WHERE owner=? AND checkout IS NULL AND charge IS NULL AND created<unixepoch()-1800", user);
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
        db.update("DELETE FROM recap_orders WHERE checkout IS NULL AND charge IS NULL AND created<unixepoch()-1800");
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
        return billingReady && !recurringEnabled() && router != null && enabled() && "XTR".equals(currency) && amount == price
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
                WHERE payload=? AND owner=? AND price=? AND purpose='subscription' AND created>unixepoch()-1800
                  AND first_charge IS NULL
                  AND EXISTS (SELECT 1 FROM recap_plans p WHERE p.id=recap_checkouts.plan_id AND p.enabled=1
                      AND p.price=recap_checkouts.plan_price AND p.revision=recap_checkouts.revision AND p.quota=recap_checkouts.quota
                      AND p.schedule_limit=recap_checkouts.schedule_limit
                      AND COALESCE((SELECT quota FROM recap_overrides
                          WHERE owner=recap_checkouts.owner AND plan_id=p.id),p.quota)
                          =recap_checkouts.quota+recap_checkouts.quota_delta)
                  AND NOT EXISTS (SELECT 1 FROM recap_checkouts other WHERE other.owner=recap_checkouts.owner
                      AND other.payload<>recap_checkouts.payload AND other.reserved_until>unixepoch())
                  AND ((replaces_charge IS NULL AND %s)
                    OR EXISTS (SELECT 1 FROM recap_orders o JOIN recap_recurring r
                        ON r.owner=o.owner AND r.expires=o.expires AND r.plan_id=o.plan_id
                        WHERE o.id=recap_checkouts.order_id AND o.owner=recap_checkouts.owner AND o.refunded=0
                          AND r.charge=recap_checkouts.replaces_charge AND o.expires>unixepoch()
                          AND (o.contract_charge IS NULL OR o.contract_charge=r.charge)
                          AND o.charge IS NOT NULL AND %s
                          AND CASE WHEN recap_checkouts.payload GLOB 'rs.refresh.*' THEN (%s)
                                   ELSE COALESCE(o.plan_price,o.price)<recap_checkouts.price END))
                  AND (pre_checkout IS NULL OR pre_checkout=?) AND EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)
                """.formatted(RecapSubscriptions.initialAllowed("recap_checkouts.owner"),
                        RecapSubscriptions.REPLACEMENT_SAFE, RecapSubscriptions.EXHAUSTED),query,payload,user,amount,query)==1;
    }

    enum Settlement { APPLIED, REVIEW, IGNORED }

    // Commit the renewal cutoff and the payment review entry together, before notifying Telegram.
    Settlement settle(long owner, String payload, String currency, int amount, String charge,
                      Integer expiration, boolean recurring, boolean first) {
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
        return transaction.execute(status -> {
            reserveCheckoutWriter();
            boolean applied = recurring
                    ? recordSubscriptionInTransaction(owner, payload, currency, amount, charge, expiration, true, first)
                    : recordUpgradeInTransaction(owner, payload, currency, amount, charge);
            if (applied) return Settlement.APPLIED;
            return recordUnappliedSubscription(owner, payload, currency, amount, charge)
                    ? Settlement.REVIEW : Settlement.IGNORED;
        });
    }

    boolean recordSubscription(long user,String payload,String currency,int amount,String charge,Integer expiration,
                               boolean recurring,boolean firstRecurring) {
        if (!"XTR".equals(currency)||charge==null||charge.isBlank()||!recurring||expiration==null) return false;
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
            reserveCheckoutWriter();
            return recordSubscriptionInTransaction(user, payload, currency, amount, charge, expiration, recurring, firstRecurring);
        });
    }

    private boolean recordSubscriptionInTransaction(long user,String payload,String currency,int amount,String charge,Integer expiration,
                                                 boolean recurring,boolean firstRecurring) {
        if (!"XTR".equals(currency)||charge==null||charge.isBlank()||!recurring||expiration==null) return false;
        record Contract(String plan, int quota, int revision, int delta, String firstCharge, String previous, int scheduleLimit) {}
        Contract contract = db.query("""
                SELECT plan_id,quota,revision,quota_delta,first_charge,replaces_charge,schedule_limit FROM recap_checkouts
                WHERE payload=? AND owner=? AND price=? AND purpose='subscription' AND pre_checkout IS NOT NULL
                  AND (stop_after IS NULL OR ?<=stop_after)
                  AND NOT EXISTS (SELECT 1 FROM recap_refunds WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_refund_approvals WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_adjustments WHERE charge=?)
                """, (rs,n) -> new Contract(rs.getString(1),rs.getInt(2),rs.getInt(3),rs.getInt(4),rs.getString(5),rs.getString(6),rs.getInt(7)),
                payload,user,amount,expiration,charge,charge,charge,charge).stream().findFirst().orElse(null);
        if (contract == null || firstRecurring != (contract.firstCharge() == null)) return false;
        if (firstRecurring) {
            if (db.update("""
                    UPDATE recap_checkouts SET first_charge=?, reserved_until=NULL
                    WHERE payload=? AND first_charge IS NULL
                    """, charge,payload) != 1) return false;
        }
        // Either a delayed first receipt or an old renewal can arrive after a fresh purchase.
        // Preserve explicit cutoffs for historical periods of an upgraded subscription.
        if ((!firstRecurring || contract.previous() == null) && db.update("""
                UPDATE recap_checkouts SET stop_after=0,cancel_retry_at=unixepoch()
                WHERE payload=? AND stop_after IS NULL AND EXISTS(
                    SELECT 1 FROM recap_recurring r WHERE r.owner=recap_checkouts.owner
                      AND r.expires>unixepoch() AND r.charge<>recap_checkouts.first_charge)
                """, payload) == 1) return false;
        if (firstRecurring && contract.previous() != null) {
            // A different approved upgrade or renewal may have settled while this receipt was delayed.
            // Stop the late contract and let the existing payment review queue refund its charge.
            if (db.update("""
                    UPDATE recap_checkouts SET stop_after=0,cancel_retry_at=unixepoch()
                    WHERE payload=? AND EXISTS(
                        SELECT 1 FROM recap_recurring r WHERE r.owner=recap_checkouts.owner
                          AND (r.charge<>recap_checkouts.replaces_charge OR r.expires<>(
                              SELECT expires FROM recap_orders WHERE id=recap_checkouts.order_id)))
                    """,payload) == 1) return false;
            // Keep both periods. Only the superseded Telegram contract must stop renewing.
            db.update("""
                    UPDATE recap_checkouts SET stop_after=(
                        SELECT expires FROM recap_orders WHERE id=(SELECT order_id FROM recap_checkouts WHERE payload=?)),
                        cancel_retry_at=CASE WHEN NOT EXISTS(SELECT 1 FROM recap_recurring
                            WHERE owner=? AND charge=? AND cancelled=1) THEN unixepoch() END
                    WHERE owner=? AND first_charge=?
                    """, payload,user,contract.previous(),user,contract.previous());
        }
        String plan = contract.plan();
        int quota = contract.quota();
        // Freeze the accepted offer for the initial payment. Renewals still
        // use the current personal allowance or the original catalog quota.
        int override=firstRecurring ? quota + contract.delta() : db.queryForObject("SELECT COALESCE((SELECT quota FROM recap_overrides WHERE owner=? AND plan_id=?),?)",Integer.class,user,plan,quota);
        String id="sub."+UUID.randomUUID();
        if(db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,admin_ref,charge,expires,plan_id,plan_price,plan_quota,contract_charge,schedule_limit)
                VALUES(?,?,?,?,?,unixepoch(),?,?,?, ?,?,?,?,?,?)
                """,id,user,amount,override,1048575,override,UUID.randomUUID().toString().replace("-",""),charge,expiration,plan,amount,quota,firstRecurring ? charge : contract.firstCharge(),contract.scheduleLimit())!=1) return false;
        db.update("""
                INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan,revision,notice_after)
                VALUES(?,?,?,?,0,NULL,?,0) ON CONFLICT(owner) DO UPDATE SET
                plan_id=excluded.plan_id,charge=excluded.charge,expires=excluded.expires,
                cancelled=CASE WHEN excluded.charge=recap_recurring.charge
                    THEN recap_recurring.cancelled ELSE 0 END,
                pending_plan=CASE WHEN excluded.charge=recap_recurring.charge
                    THEN recap_recurring.pending_plan END,
                revision=excluded.revision,notice_after=0,
                updated=MAX(updated+1,unixepoch())
                WHERE excluded.expires>recap_recurring.expires OR recap_recurring.charge=?
                """,user,plan,firstRecurring ? charge : contract.firstCharge(),expiration,contract.revision(),firstRecurring ? contract.previous() : null);
        return true;
    }

    boolean recordUpgrade(long user,String payload,String currency,int amount,String charge) {
        if(!"XTR".equals(currency)||charge==null||charge.isBlank()) return false;
        return new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
            reserveCheckoutWriter();
            return recordUpgradeInTransaction(user, payload, currency, amount, charge);
        });
    }

    private boolean recordUpgradeInTransaction(long user,String payload,String currency,int amount,String charge) {
        if(!"XTR".equals(currency)||charge==null||charge.isBlank()) return false;
        record Change(String order, String plan, int price, int quota, int delta,
                      String oldPlan, int oldPrice, int oldQuota, long expires, int scheduleLimit, int oldScheduleLimit) {}
        Change change = db.query("""
                SELECT c.order_id,c.plan_id,c.plan_price,c.quota,c.quota_delta*c.period_seconds/2592000,
                       o.plan_id,o.plan_price,o.plan_quota,o.expires,c.schedule_limit,o.schedule_limit
                FROM recap_checkouts c JOIN recap_orders o ON o.id=c.order_id AND o.owner=c.owner
                WHERE c.payload=? AND c.owner=? AND c.price=? AND c.purpose='upgrade'
                  AND c.pre_checkout IS NOT NULL AND c.first_charge IS NULL
                  AND o.refunded=0 AND o.expires>unixepoch() AND o.plan_quota=c.quota-c.quota_delta
                  AND NOT EXISTS (SELECT 1 FROM recap_refunds WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_refund_approvals WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_adjustments WHERE charge=?)
                """, (rs,n) -> new Change(rs.getString(1),rs.getString(2),rs.getInt(3),rs.getInt(4),
                        rs.getInt(5),rs.getString(6),rs.getInt(7),rs.getInt(8),rs.getLong(9),rs.getInt(10),rs.getInt(11)),
                payload,user,amount,charge,charge,charge,charge).stream().findFirst().orElse(null);
        if (change == null) return false;
        if (db.update("UPDATE recap_checkouts SET first_charge=?,reserved_until=NULL WHERE payload=? AND first_charge IS NULL",
                charge,payload)!=1) return false;
        int delta = change.delta();
        String targetPlan = change.plan();
        db.update("""
                UPDATE recap_orders SET quota=quota+?,remaining=remaining+?,plan_id=?,plan_price=?,plan_quota=?,schedule_limit=?
                WHERE id=? AND owner=?
                """,delta,delta,targetPlan,change.price(),change.quota(),change.scheduleLimit(),change.order(),user);
        db.update("""
                INSERT INTO recap_adjustments(charge,payload,owner,order_id,price,quota_delta,remaining_delta,
                    old_plan_id,old_plan_price,old_plan_quota,plan_id,expires,old_schedule_limit) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,charge,payload,user,change.order(),amount,delta,delta,change.oldPlan(),change.oldPrice(),
                change.oldQuota(),targetPlan,change.expires(),change.oldScheduleLimit());
        db.update("""
                UPDATE recap_checkouts SET stop_after=?,cancel_retry_at=(
                    SELECT CASE WHEN r.cancelled=0 THEN COALESCE(recap_checkouts.cancel_retry_at, unixepoch()) END
                    FROM recap_recurring r WHERE r.charge=recap_checkouts.first_charge
                )
                WHERE purpose='subscription' AND first_charge=(
                    SELECT charge FROM recap_recurring WHERE owner=? AND expires=?
                )
                """,change.expires(),user,change.expires());
        db.update("""
                UPDATE recap_recurring SET plan_id=?,pending_plan=?,notice_after=0,updated=MAX(updated+1,unixepoch())
                WHERE owner=? AND expires=?
                """,targetPlan,targetPlan,user,change.expires());
        db.update("INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason) VALUES(?,'upgrade',?,?,'bot','prorated Stars upgrade')",user,targetPlan,delta);
        return true;
    }

    private void reserveCheckoutWriter() {
        // BEGIN DEFERRED snapshots cannot be promoted after another WAL writer commits.
        db.update("UPDATE recap_checkouts SET payload=payload WHERE 0");
    }

    record ApprovedRefund(long owner, String charge, String payload, int price, boolean legacy) {}

    private boolean recordUnappliedSubscription(long owner, String payload, String currency, int price, String charge) {
        if (!"XTR".equals(currency) || charge == null || charge.isBlank()) return false;
        return db.update("""
                INSERT INTO recap_payment_review(charge,owner,payload,price)
                SELECT ?,c.owner,c.payload,c.price FROM recap_checkouts c
                WHERE c.payload=? AND c.owner=? AND c.price=? AND c.pre_checkout IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_adjustments WHERE charge=?)
                  AND NOT EXISTS (SELECT 1 FROM recap_refunds WHERE charge=?)
                ON CONFLICT(charge) DO NOTHING
                """, charge, payload, owner, price, charge, charge, charge) == 1;
    }

    List<ApprovedRefund> claimPaymentRefunds() {
        return db.query("""
                UPDATE recap_refund_approvals
                SET retry_after=unixepoch()+CASE WHEN attempts<7 THEN 900 ELSE 86400 END,
                    attempts=MIN(attempts+1, 8)
                WHERE charge IN (
                    SELECT q.charge FROM recap_refund_approvals q JOIN recap_refundable p
                      ON p.charge=q.charge AND p.owner=q.owner AND p.price=q.price AND p.kind=q.kind
                    WHERE q.retry_after<=unixepoch()
                    ORDER BY q.retry_after,q.charge LIMIT 5
                )
                RETURNING owner,charge,payload,price,kind
                """, (rs, row) -> new ApprovedRefund(rs.getLong(1),rs.getString(2),rs.getString(3),
                        rs.getInt(4),"legacy".equals(rs.getString(5))));
    }

    void deferPaymentRefund(ApprovedRefund payment, int seconds) {
        db.update("""
                UPDATE recap_refund_approvals SET retry_after=MAX(retry_after,unixepoch()+?)
                WHERE owner=? AND charge=?
                """, seconds, payment.owner(), payment.charge());
    }

    boolean refundSubscription(long user,String payload,String currency,int amount,String charge) {
        if (!"XTR".equals(currency)||charge==null||charge.isBlank()) return false;
        var order=db.query("SELECT id,refunded FROM recap_orders WHERE owner=? AND charge=? AND price=? AND plan_id IS NOT NULL",
                (rs,n)->new Object[]{rs.getString(1),rs.getInt(2)},user,charge,amount).stream().findFirst();
        if(order.isPresent()) return ((Integer)order.get()[1])==0 && refund(user,(String)order.get()[0],amount,charge,true);
        record Adjustment(String order, int points, String prior, int priorPrice, int priorQuota,
                          String target, long end, boolean refunded, int priorScheduleLimit) {}
        var adjustment = db.query("""
                SELECT order_id,quota_delta,old_plan_id,old_plan_price,old_plan_quota,plan_id,expires,refunded,old_schedule_limit
                FROM recap_adjustments WHERE owner=? AND charge=? AND price=? AND payload=?
                """, (rs,n) -> new Adjustment(rs.getString(1),rs.getInt(2),rs.getString(3),rs.getInt(4),
                        rs.getInt(5),rs.getString(6),rs.getLong(7),rs.getBoolean(8),rs.getInt(9)),user,charge,amount,payload)
                .stream().findFirst().orElse(null);
        if (adjustment != null) {
            if (adjustment.refunded()) return false;
            return new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource())).execute(status -> {
                if (db.update("UPDATE recap_adjustments SET refunded=1 WHERE charge=? AND refunded=0",charge)!=1) return false;
                // Keep later upgrades, but make their rollback skip the refunded tier.
                db.update("""
                        UPDATE recap_adjustments SET old_plan_id=?,old_plan_price=?,old_plan_quota=?,old_schedule_limit=?
                        WHERE order_id=? AND old_plan_id=? AND refunded=0
                        """,adjustment.prior(),adjustment.priorPrice(),adjustment.priorQuota(),adjustment.priorScheduleLimit(),adjustment.order(),adjustment.target());
                // One active job per owner. The part of the refund not covered by
                // the available balance must also be withheld on release/settlement.
                db.update("""
                        UPDATE recap_job_allocations SET revoked=MIN(points,revoked+MAX(0,?-o.remaining))
                        FROM recap_orders o WHERE order_id=o.id AND o.id=? AND o.owner=?
                        """,adjustment.points(),adjustment.order(),user);
                db.update("""
                        UPDATE recap_orders SET quota=MAX(0,quota-?),remaining=MAX(0,remaining-?)
                        WHERE id=? AND owner=?
                        """,adjustment.points(),adjustment.points(),adjustment.order(),user);
                if (db.update("""
                        UPDATE recap_orders SET plan_id=?,plan_price=?,plan_quota=?,schedule_limit=?
                        WHERE id=? AND owner=? AND plan_id=? AND refunded=0
                        """,adjustment.prior(),adjustment.priorPrice(),adjustment.priorQuota(),adjustment.priorScheduleLimit(),
                        adjustment.order(),user,adjustment.target()) == 1) {
                    db.update("""
                            UPDATE recap_recurring SET plan_id=?,pending_plan=NULL,notice_after=0,updated=MAX(updated+1,unixepoch())
                            WHERE owner=? AND expires=? AND plan_id=?
                            """,adjustment.prior(),user,adjustment.end(),adjustment.target());
                }
                db.update("""
                        INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason)
                        VALUES(?,'upgrade_refund',?,-?,'bot','Stars refund')
                        """,user,adjustment.target(),adjustment.points());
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
            String source = subscription ? "plan_id IS NOT NULL"
                    : "plan_id IS NULL AND (checkout IS NOT NULL OR charge IS NOT NULL)";
            if (db.update("""
                    UPDATE recap_orders SET charge=?, refunded=1, expires=COALESCE(expires,unixepoch())
                    WHERE owner=? AND id=? AND price=? AND %s AND refunded=0
                      AND (charge IS NULL OR charge=?)
                      AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=? AND id<>?)
                    """.formatted(source), charge, user, id, amount, charge, charge, id) != 1) return false;

            if (subscription) {
                // Only a refund of the current period retires this Telegram
                // contract. Keep its cancellation durable after removing access.
                record Renewal(String charge, long expires, boolean renewing) {}
                var retired = db.query("""
                        DELETE FROM recap_recurring WHERE owner=?
                        AND EXISTS(SELECT 1 FROM recap_orders o WHERE o.id=? AND o.expires=recap_recurring.expires
                            AND (o.contract_charge IS NULL OR o.contract_charge=recap_recurring.charge)
                            AND o.plan_id=recap_recurring.plan_id)
                        RETURNING charge,expires,cancelled=0
                        """, (rs, row) -> new Renewal(rs.getString(1), rs.getLong(2), rs.getBoolean(3)), user, id);
                for (var renewal : retired) {
                    db.update("""
                            UPDATE recap_checkouts SET stop_after=COALESCE(stop_after,?),
                                cancel_retry_at=CASE WHEN ? THEN COALESCE(cancel_retry_at,unixepoch()) END
                            WHERE owner=? AND first_charge=? AND ?>unixepoch()
                            """, renewal.expires(), renewal.renewing(), user, renewal.charge(), renewal.expires());
                }
                return true;
            }
            // Remove only the unused part of this period. A future period
            // contributes exactly 30 days, an expired one contributes nothing.
            // Invalidate any reminder lease tied to the previous end date.
            db.update("""
                    UPDATE recap_orders AS later
                    SET expires=later.expires-MIN(2592000, removed.expires-unixepoch()), reminder=0
                    FROM recap_orders AS removed
                    WHERE removed.id=? AND removed.expires>unixepoch()
                      AND later.owner=removed.owner AND later.charge IS NOT NULL AND later.refunded=0
                      AND later.plan_id IS NULL AND later.expires>removed.expires
                    """, id);
            return true;
        });
    }

    static class Exhausted extends RuntimeException { }

    String generate(long user, String id, String instruction, String export, Runnable check) {
        check.run();
        RecapRouter.checkSize(instruction, export);
        int bytes = export.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (!enabled() || router == null || db.update("""
                UPDATE recap_orders SET remaining=remaining-1,
                  paid_today=CASE WHEN paid_day=unixepoch()/86400 THEN paid_today+1 ELSE 1 END,
                  paid_day=unixepoch()/86400
                WHERE owner=? AND id=? AND remaining>0 AND refunded=0 AND charge IS NOT NULL
                  AND plan_id IS NULL AND expires>unixepoch() AND expires<=unixepoch()+2592000 AND max_bytes>=?
                """, user, id, bytes) != 1) throw new Exhausted();
        return router.generate(instruction, export, check);
    }

    static final String FREE = "daily";
    String providerNames() { return router == null ? "" : router.providerNames(false); }
    String disclosure(String id) { return FREE.equals(id) ? router.providerNames(true) : providerNames(); }

    Optional<Pass> access(long user) {
        if (enabled() && router != null && god(user)) return Optional.of(new Pass(GOD, 0, Integer.MAX_VALUE, AiVault.MAX_BYTES));
        var paid = activeLegacy(user);
        if (paid.isPresent() || !enabled() || router == null || !router.hasFree()) return paid;
        if (activeOrder(user, false).isPresent()) return Optional.empty();
        int used = db.queryForObject("""
                SELECT COALESCE((SELECT used FROM recap_free_day WHERE owner=? AND day=unixepoch()/86400),0)
                """, Integer.class, user);
        return Optional.of(new Pass(FREE, 0, 3 - used, Math.min(64, kb) * 1024));
    }

    String generateGod(long user, String instruction, String export, Runnable check) {
        check.run();
        RecapRouter.checkSize(instruction, export);
        if (!enabled() || router == null || !god(user)) throw new Exhausted();
        return router.generate(instruction, export, check);
    }

    String generateFree(long user, String instruction, String export, Runnable check) {
        check.run();
        if (!enabled() || router == null || !router.hasFree()
                || export.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > Math.min(64, kb) * 1024) {
            throw new Exhausted();
        }
        RecapRouter.checkSize(instruction, export);
        if (db.update("""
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
