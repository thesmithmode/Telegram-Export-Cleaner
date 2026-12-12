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

    RecapPasses(JdbcTemplate db, AiVault vault, AiProviders providers, ObjectMapper json,
                @Value("${RECAP_STARS_CONFIG:}") String config) {
        this.db = db;
        this.vault = vault;
        if (config.isBlank()) {
            router = null;
            price = quota = kb = 0;
            terms = support = "";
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

    boolean enabled() { return router != null && vault.enabled(); }
    String routes() { return router.disclosure(); }

    Optional<Pass> active(long user) {
        if (!enabled()) return Optional.empty();
        return db.query("""
                SELECT id, expires, remaining, max_bytes FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND expires<=unixepoch()+2592000
                ORDER BY expires, id LIMIT 1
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
        return enabled() && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_sales WHERE id=1 AND paused=0)", Boolean.class));
    }

    // Only the billing screen issues invoices. Limit Telegram sends across
    // restarts as well as duplicate callbacks within a single polling batch.
    Optional<String> invoiceOrder(long user) {
        return Optional.ofNullable(order(user, 60));
    }

    String order(long user) {
        return order(user, 0);
    }

    private String order(long user, int cooldown) {
        if (!enabled() || active(user).isPresent()) throw new AiVault.Unavailable();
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
        return enabled() && "XTR".equals(currency) && amount == price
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
        if (refund) return refund(user, id, amount, charge);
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

    private boolean refund(long user, String id, int amount, String charge) {
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
        return transaction.execute(status -> {
            // Claim the refund before reading the schedule, under the SQLite
            // writer lock. Refund-before-payment creates no time to remove.
            if (db.update("""
                    UPDATE recap_orders SET charge=?, refunded=1, expires=COALESCE(expires,unixepoch())
                    WHERE owner=? AND id=? AND price=? AND checkout IS NOT NULL AND refunded=0
                      AND (charge IS NULL OR charge=?)
                      AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=? AND id<>?)
                    """, charge, user, id, amount, charge, charge, id) != 1) return false;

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
