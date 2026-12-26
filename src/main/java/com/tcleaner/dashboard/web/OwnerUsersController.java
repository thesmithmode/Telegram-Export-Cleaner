package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.service.stats.PeriodResolver;
import com.tcleaner.dashboard.service.stats.StatsPeriod;
import java.time.LocalDate;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Owner-only user and payment summaries. */
@RestController
@RequestMapping("/dashboard/api/stars/users")
public class OwnerUsersController {
    private final JdbcTemplate db;
    private final PeriodResolver periods;
    public OwnerUsersController(JdbcTemplate db, PeriodResolver periods) { this.db = db; this.periods = periods; }
    private static void requireOwner(DashboardUserDetails p) {
        if (p == null || p.getDashboardRole() != DashboardRole.ADMIN) throw new AccessDeniedException("Доступ запрещён");
    }
    public record User(long owner, String username, String displayName, String status, Long firstPurchase,
                       long renewals, long purchases, long gifts, long totalExports, long totalMessages,
                       long totalBytes, String lastSeen, boolean lifetimeHistory, Long historyUntil,
                       Long paidUntil, Long giftUntil, Long compensationUntil, Long nextExpiry) { }
    public record Page(List<User> content, int number, int size, long totalElements, long totalPages) { }
    public record Counts(long firstPurchases, long repeatPurchases, long renewals, long unknownPayments,
                         long gifts, long spent, long freeSpent) { }
    public record Purchase(String id, long created, Long expires, String plan, int quota, int remaining,
                           int price, boolean refunded, String kind, int compensations, boolean hasSpend) { }
    public record Gift(String id, long expires, String plan, int quota, int remaining, boolean revoked,
                       boolean fullHistory) { }
    public record Detail(User user, Counts counts, List<Purchase> purchases, List<Gift> gifts, List<Gift> compensations, boolean modernRights, boolean historyAccess) { }
    private static final String OWNERS = """
            SELECT bot_user_id owner FROM bot_users UNION SELECT owner FROM recap_orders WHERE charge IS NOT NULL
            UNION SELECT owner FROM recap_grants UNION SELECT owner FROM export_premium
            UNION SELECT owner FROM recap_free UNION SELECT owner FROM recap_payment_review
            """;
    private static final String BASE = """
            WITH owners AS (%s), active AS (
              SELECT owner, expires, 'paid' kind, 1 full_history FROM recap_orders
              WHERE charge IS NOT NULL AND refunded=0 AND expires>unixepoch() AND expires<=unixepoch()+2592000
              UNION ALL
              SELECT owner, expires, CASE WHEN plan_id='compensation' THEN 'compensation' ELSE 'gift' END,
                     full_history FROM recap_grants WHERE revoked=0 AND expires>unixepoch()
            ), terms AS (
              SELECT owner, min(expires) next_expiry, max(expires) FILTER (WHERE full_history=1) history_until,
                     min(expires) FILTER (WHERE kind='paid') paid_until,
                     min(expires) FILTER (WHERE kind='gift') gift_until,
                     min(expires) FILTER (WHERE kind='compensation') compensation_until
              FROM active GROUP BY owner
            ), summary AS (
              SELECT owners.owner, b.username, b.display_name, %s,
                t.next_expiry,t.history_until,t.paid_until,t.gift_until,t.compensation_until,
                p.owner IS NOT NULL lifetime_history,
                CASE WHEN %s THEN 'god'
                     WHEN t.paid_until IS NOT NULL THEN 'paid'
                     WHEN t.gift_until IS NOT NULL THEN 'gift'
                     WHEN p.owner IS NOT NULL THEN 'history'
                     ELSE 'free' END status,
                (SELECT CASE WHEN o.contract_charge IS NOT NULL THEN o.created END FROM recap_orders o
                    WHERE o.owner=owners.owner AND o.charge IS NOT NULL ORDER BY o.created,o.id LIMIT 1) first_purchase,
                (SELECT COUNT(*) FROM recap_orders o WHERE o.owner=owners.owner AND o.charge IS NOT NULL
                     AND o.contract_charge IS NOT NULL AND o.contract_charge<>o.charge) renewals,
                (SELECT COUNT(*) FROM recap_orders o WHERE o.owner=owners.owner AND o.charge IS NOT NULL
                     AND o.contract_charge=o.charge) purchases,
                (SELECT COUNT(*) FROM recap_grants g WHERE g.owner=owners.owner AND g.plan_id<>'compensation') gifts
              FROM owners LEFT JOIN bot_users b ON b.bot_user_id=owners.owner
              LEFT JOIN terms t ON t.owner=owners.owner
              LEFT JOIN export_premium p ON p.owner=owners.owner %s
              %s
            )
            """;
    // SQLite writes UTC without a zone. Normalize only the returned projection;
    // the indexed source times and the existing ledger/period sort remain unchanged.
    private static final String SELECT_USERS =
            " SELECT *,strftime('%Y-%m-%dT%H:%M:%fZ',last_seen) AS last_seen_utc FROM summary";
    private boolean hasGodMode() {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name='god_mode')", Boolean.class));
    }
    private String owners(boolean god) { return OWNERS + (god ? " UNION SELECT owner FROM god_mode" : ""); }
    private String base(boolean god, StatsPeriod period) {
        String fields = period == null
                ? "COALESCE(b.total_exports,0) total_exports,COALESCE(b.total_messages,0) total_messages,"
                    + "COALESCE(b.total_bytes,0) total_bytes,b.last_seen"
                : "COALESCE(m.total_exports,0) total_exports,COALESCE(m.total_messages,0) total_messages,"
                    + "COALESCE(m.total_bytes,0) total_bytes,m.last_seen";
        String join = period == null ? "" : "LEFT JOIN (SELECT bot_user_id,COUNT(*) total_exports, "
                + "COALESCE(SUM(messages_count),0) total_messages,COALESCE(SUM(bytes_count),0) total_bytes, "
                + "MAX(started_at) last_seen FROM export_events WHERE started_at >= ?"
                + " AND started_at <= ? GROUP BY bot_user_id) m ON m.bot_user_id=owners.owner";
        return BASE.formatted(owners(god), fields,
                god ? "EXISTS (SELECT 1 FROM god_mode gm WHERE gm.owner=owners.owner)" : "0",
                god ? "AND p.history_access=1" : "", join);
    }
    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }
    private static User user(ResultSet rs, int index) throws SQLException {
        long first = rs.getLong("first_purchase");
        Long firstPurchase = rs.wasNull() ? null : first;
        return new User(rs.getLong("owner"), rs.getString("username"), rs.getString("display_name"),
                rs.getString("status"), firstPurchase, rs.getLong("renewals"), rs.getLong("purchases"), rs.getLong("gifts"),
                rs.getLong("total_exports"), rs.getLong("total_messages"), rs.getLong("total_bytes"), rs.getString("last_seen_utc"),
                rs.getBoolean("lifetime_history"), nullableLong(rs, "history_until"),
                nullableLong(rs, "paid_until"), nullableLong(rs, "gift_until"),
                nullableLong(rs, "compensation_until"), nullableLong(rs, "next_expiry"));
    }
    @GetMapping
    @Transactional(readOnly = true)
    public Page users(@AuthenticationPrincipal DashboardUserDetails principal,
                      @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
                      @RequestParam(defaultValue = "status") String sort,
                      @RequestParam(defaultValue = "asc") String direction,
                      @RequestParam(defaultValue = "all") String period,
                      @RequestParam(defaultValue = "") String q,
                      @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        requireOwner(principal);
        if (page < 0 || size < 1 || size > 100 || !(direction.equals("asc") || direction.equals("desc"))) {
            throw new IllegalArgumentException("Invalid pagination or direction");
        }
        String column = switch (sort) {
            case "status" -> "status";
            case "expiry" -> "next_expiry IS NULL, next_expiry";
            case "name" -> "COALESCE(NULLIF(display_name,''),username,'') COLLATE NOCASE";
            case "username" -> "COALESCE(username,'') COLLATE NOCASE";
            case "start" -> "first_purchase";
            case "renewals" -> "renewals";
            case "owner" -> "owner";
            case "exports" -> "total_exports";
            case "messages" -> "total_messages";
            case "bytes" -> "total_bytes";
            case "lastSeen" -> "last_seen";
            default -> throw new IllegalArgumentException("Invalid sort");
        };
        boolean god = hasGodMode();
        String query = q.strip();
        String search = query.replaceFirst("^@+", "");
        // A numeric Telegram ID must never select a different user's matching nickname.
        String match = query.matches("[0-9]+") ? "CAST(owner AS TEXT)=?"
                : "instr(lower(username),lower(?))>0";
        String filter = " WHERE (?='' OR " + match + ")";
        long count = db.queryForObject("SELECT COUNT(*) FROM (" + owners(god)
                + ") LEFT JOIN bot_users b ON b.bot_user_id=owner" + filter, Long.class, search, search);
        StatsPeriod resolved = "all".equalsIgnoreCase(period) ? null : periods.resolve(period, from, to);
        List<Object> args = new java.util.ArrayList<>();
        if (resolved != null) {
            args.add(resolved.fromSql());
            args.add(resolved.toSql());
        }
        args.add(search);
        args.add(search);
        args.add(size);
        args.add((long) page * size);
        List<User> rows = db.query(base(god, resolved)
                + SELECT_USERS + filter + " ORDER BY " + column + " "
                + direction + ", owner ASC LIMIT ? OFFSET ?", OwnerUsersController::user,
                args.toArray());
        return new Page(rows, page, size, count, (count + size - 1) / size);
    }
    @GetMapping("/{owner}")
    @Transactional(readOnly = true)
    public Detail detail(@AuthenticationPrincipal DashboardUserDetails principal, @PathVariable long owner) {
        requireOwner(principal);
        if (owner <= 0) throw new IllegalArgumentException("Invalid Telegram ID");
        boolean modernRights = hasGodMode();
        List<User> users = db.query(base(modernRights, null) + SELECT_USERS + " WHERE owner=?", OwnerUsersController::user, owner);
        User user = users.isEmpty() ? new User(owner, null, null, "free", null, 0, 0, 0, 0, 0, 0, null, false, null, null, null, null, null) : users.get(0);
        Counts counts = db.queryForObject("""
                WITH payments AS (
                    SELECT charge,contract_charge,ROW_NUMBER() OVER (ORDER BY created,id) AS payment_number
                    FROM recap_orders WHERE owner=? AND charge IS NOT NULL
                )
                SELECT COUNT(*) FILTER (WHERE payment_number=1 AND contract_charge=charge),
                  COUNT(*) FILTER (WHERE payment_number>1 AND contract_charge=charge),
                  COUNT(*) FILTER (WHERE contract_charge IS NOT NULL AND contract_charge<>charge),
                  COUNT(*) FILTER (WHERE contract_charge IS NULL),
                  (SELECT COUNT(*) FROM recap_grants WHERE owner=? AND plan_id<>'compensation'),
                  (SELECT COALESCE(SUM(-delta),0) FROM recap_usage WHERE owner=? AND delta<0 AND kind IN ('summary','question') AND plan_id<>'free'),
                  (SELECT COALESCE(SUM(-delta),0) FROM recap_usage WHERE owner=? AND delta<0 AND kind IN ('summary','question') AND plan_id='free')
                FROM payments
                """, (rs, i) -> new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getLong(5), rs.getLong(6), rs.getLong(7)), owner, owner, owner, owner);
        List<Purchase> purchases = db.query("""
                SELECT admin_ref,created,expires,plan_id,quota,remaining,price,refunded,
                  CASE WHEN contract_charge IS NULL THEN 'unknown' WHEN contract_charge=charge THEN 'purchase'
                       ELSE 'renewal' END kind, compensations, %s
                FROM recap_orders WHERE owner=? AND charge IS NOT NULL ORDER BY created DESC,id DESC
                """.formatted(StarsAdminController.HAS_SPEND), (rs, i) -> new Purchase(rs.getString(1), rs.getLong(2), nullableLong(rs, "expires"),
                        rs.getString(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getBoolean(8),
                        rs.getString(9), rs.getInt(10), rs.getBoolean(11)), owner);
        List<Gift> gifts = db.query("""
                SELECT id,expires,plan_id,quota,remaining,revoked,full_history FROM recap_grants
                WHERE owner=? AND plan_id<>'compensation' ORDER BY expires DESC,id DESC
                """, (rs, i) -> new Gift(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getInt(4),
                        rs.getInt(5), rs.getBoolean(6), rs.getBoolean(7)), owner);
        List<Gift> compensations = db.query("""
                SELECT id,expires,plan_id,quota,remaining,revoked,full_history FROM recap_grants
                WHERE owner=? AND plan_id='compensation' ORDER BY expires DESC,id DESC
                """, (rs, i) -> new Gift(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getInt(4),
                        rs.getInt(5), rs.getBoolean(6), rs.getBoolean(7)), owner);
        boolean historyAccess = Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM export_premium WHERE owner=? "
                + (modernRights ? "AND history_access=1" : "") + ")", Boolean.class, owner));
        return new Detail(user, counts, purchases, gifts, compensations, modernRights, historyAccess);
    }
}
