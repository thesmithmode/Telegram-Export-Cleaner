package com.tcleaner.bot;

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
            var node = json.readTree(config);
            price = node.path("price").asInt();
            quota = node.path("quota").asInt();
            kb = node.path("kb").asInt();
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

    boolean enabled() { return router != null && vault.enabled(); }
    String routes() { return router.disclosure(); }

    Optional<Pass> active(long user) {
        if (!enabled()) return Optional.empty();
        return db.query("""
                SELECT id, expires, remaining, max_bytes FROM recap_orders
                WHERE owner=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                ORDER BY expires DESC LIMIT 1
                """, (rs, i) -> new Pass(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)), user)
                .stream().findFirst();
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
        String id = UUID.randomUUID().toString();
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

    boolean approve(long user, String id, String query, String currency, int amount) {
        return enabled() && "XTR".equals(currency) && amount == price && db.update("""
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
        // A refund may be replayed or arrive before its successful payment.
        return db.update("""
                UPDATE recap_orders SET charge=?, refunded=?, expires=unixepoch()+2592000
                WHERE owner=? AND id=? AND price=? AND checkout IS NOT NULL AND refunded=0
                AND NOT EXISTS (SELECT 1 FROM recap_orders WHERE charge=? AND id<>?)
                AND (charge IS NULL OR (?=1 AND charge=?))
                """, charge, refund ? 1 : 0, user, id, amount, charge, id, refund ? 1 : 0, charge) == 1;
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
                  AND expires>unixepoch() AND max_bytes>=?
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
