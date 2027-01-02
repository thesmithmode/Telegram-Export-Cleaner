package com.tcleaner.bot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** Export rights are independent of recap balances, provider availability and renewal settings. */
@Service
public class ExportAccess {
    private final JdbcTemplate db;

    public ExportAccess(JdbcTemplate db) {
        this.db = db;
    }

    public boolean historyLocked(long owner) {
        // Match the active period in RecapPasses, excluding queued legacy orders.
        return !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM export_premium WHERE owner=? AND history_access=1)
                    OR EXISTS(SELECT 1 FROM god_mode WHERE owner=?)
                    OR EXISTS(SELECT 1 FROM recap_grants WHERE owner=? AND full_history=1
                        AND revoked=0 AND expires>unixepoch())
                    OR EXISTS(SELECT 1 FROM recap_orders WHERE owner=? AND charge IS NOT NULL
                        AND refunded=0 AND expires>unixepoch() AND expires<=unixepoch()+2592000)
                """, Boolean.class, owner, owner, owner, owner));
    }

    static LocalDate firstFreeDate() {
        // The 7 calendar day free window includes today (UTC).
        return LocalDate.now(ZoneOffset.UTC).minusDays(6);
    }

    boolean requiresPremium(long owner, String fromDate) {
        return (fromDate == null || parseDate(fromDate).isBefore(firstFreeDate()))
                && historyLocked(owner);
    }

    private static LocalDate parseDate(String value) {
        return value.indexOf('T') >= 0 ? LocalDateTime.parse(value).toLocalDate() : LocalDate.parse(value);
    }

    public static final class PremiumRequired extends RuntimeException { }
}
