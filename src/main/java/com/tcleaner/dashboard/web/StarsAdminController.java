package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** DashboardSecurityConfig enforces verified ADMIN identity and CSRF on these routes. */
@Controller
@RequestMapping("/dashboard")
public class StarsAdminController {
    private static final BigDecimal USD_PER_CREDIT = new BigDecimal("0.004224");
    // One free summary and two included questions, each up to 272k input + 1536 output.
    private static final BigDecimal USD_PER_FREE_SUMMARY = new BigDecimal("0.1147344");
    private static final BigDecimal USD_PER_STAR = new BigDecimal("0.009945");
    private final JdbcTemplate db;
    private final String missing;
    private final SubscriptionService subscriptions;

    public StarsAdminController(JdbcTemplate db, AiVault vault, SubscriptionService subscriptions,
            @Value("${RECAP_OPENAI_API_KEY:}") String openAiKey,
            @Value("${dashboard.auth.admin.telegram-id:0}") long adminId) {
        this.db = db;
        this.subscriptions = subscriptions;
        var requirements = new java.util.StringJoiner(", ");
        if (!vault.enabled()) requirements.add("AI_ANALYSIS_ENABLED / AI_MASTER_KEY");
        if (openAiKey.isBlank()) requirements.add("RECAP_OPENAI_API_KEY");
        if (adminId <= 0) requirements.add("DASHBOARD_ADMIN_TG_ID");
        this.missing = requirements.toString();
    }

    private void requireOwner(DashboardUserDetails principal) {
        if (principal == null || principal.getDashboardRole() != DashboardRole.ADMIN) {
            throw new AccessDeniedException("Доступ запрещён");
        }
    }

    private static String actor(DashboardUserDetails principal) {
        return principal.getUsername();
    }

    private static String reason(String value) {
        if (value == null || value.isBlank() || value.strip().length() > 500) {
            throw new IllegalArgumentException("A reason of up to 500 characters is required");
        }
        return value.strip();
    }

    private static long owner(long value) {
        if (value <= 0) throw new IllegalArgumentException("Invalid Telegram ID");
        return value;
    }

    private static void pageArgs(int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw new IllegalArgumentException("Invalid pagination");
    }

    @GetMapping("/stars")
    public String page(@AuthenticationPrincipal DashboardUserDetails principal) {
        requireOwner(principal);
        return "dashboard/stars";
    }

    private static final String PENDING_PAYMENTS = """
            FROM recap_payment_review p
            WHERE NOT EXISTS (SELECT 1 FROM recap_refunds r WHERE r.charge=p.charge)
              AND NOT EXISTS (SELECT 1 FROM recap_orders o WHERE o.charge=p.charge)
              AND NOT EXISTS (SELECT 1 FROM recap_adjustments a WHERE a.charge=p.charge)
            """;

    public record Summary(boolean enabled, boolean salesPaused, long grossStars, long refundedStars, long netStars,
                          long subscriptions, long activeSubscriptions, long refunds, long paidToday, long freeToday,
                          String prepaidReserveUsd, long prepaidCredits, String usdPerCredit, long paymentsToReview,
                          boolean hasPaidPlans, String missing) { }
    // A hold lowers remaining before delivery. Only settled spend can be compensated.
    static final String HAS_SPEND = """
            remaining + (SELECT COALESCE(SUM(COALESCE(a.points-a.revoked,j.cost)),0)
                FROM recap_jobs j LEFT JOIN recap_job_allocations a ON a.job_id=j.id
                WHERE j.owner=recap_orders.owner AND COALESCE(a.order_id,j.order_id)=recap_orders.id
                  AND j.stage IN ('running','delivery') AND j.bonus=0) < quota
            """;

    public record Order(String id, long owner, int remaining, int quota, long expires, String status,
                        int version, int compensations, String username, long created, int price,
                        String planId, boolean renewal, boolean hasSpend) { }
    public record Page<T>(List<T> content, int number, int size, long totalPages, long totalElements) { }
    public record Overview(Summary summary, Page<Order> orders) { }
    public record PaymentReview(String charge, String owner, int price, Long created, Long retryAfter, String kind, String username) { }
    public record Balance(long owner, String source, String planId, long expires, int remaining, int quota,
                          String status, String grantId, String orderRef, boolean lifetimePremium, boolean temporaryPremium, String username) { }
    public record Usage(long id, long owner, long created, String kind, String planId, int delta,
                        int bytes, int tokens, int cached, int output, String actor, String reason, String username) { }
    public record Plan(String id, int price, int quota, boolean enabled, int revision, int scheduleLimit,
                       String reserveUsd, String revenueUsd) { }
    public record Override(long owner, String planId, int quota) { }

    private String usernameExpression(String owner) {
        boolean exists = Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name='bot_users')", Boolean.class));
        return exists ? "(SELECT username FROM bot_users u WHERE u.bot_user_id=" + owner + ")" : "NULL";
    }

    public record LedgerFilter(Long owner, String username, Long from, Long until, String plan, String kind, String status) { }

    // Only fixed column names enter SQL. Search treats underscores in Telegram names literally.
    private static String conditions(LedgerFilter filter, String username, boolean orders, List<Object> args) {
        StringBuilder sql = new StringBuilder();
        if (filter.owner() != null) {
            sql.append(" AND owner=?");
            args.add(owner(filter.owner()));
        }
        if (filter.username() != null && !filter.username().isBlank()) {
            sql.append(" AND instr(lower(ltrim(").append(username).append(", '@')), lower(?))>0");
            String name = filter.username().strip().replaceFirst("^@+", "");
            if (name.isBlank()) throw new IllegalArgumentException("Invalid Telegram username");
            args.add(name);
        }
        if (filter.from() != null) {
            sql.append(" AND created>=?");
            args.add(filter.from());
        }
        if (filter.until() != null) {
            sql.append(" AND created<?");
            args.add(filter.until());
        }
        if (filter.plan() != null && !filter.plan().isBlank()) {
            sql.append(" AND COALESCE(plan_id,'legacy')=?");
            args.add(filter.plan());
        }
        String category = orders ? filter.status() : filter.kind();
        if (category != null && !category.isBlank()) {
            sql.append(orders ? " AND status=?" : " AND kind=?");
            args.add(category);
        }
        return sql.toString();
    }

    @GetMapping("/api/stars")
    @ResponseBody
    @Transactional(readOnly = true)
    public Overview overview(@AuthenticationPrincipal DashboardUserDetails principal, LedgerFilter filter,
                             @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        requireOwner(principal);
        pageArgs(page, size);
        long credits = prepaidCredits();
        boolean paidPlans = hasPaidPlans();
        var summary = db.queryForObject("""
                SELECT (SELECT paused FROM recap_sales WHERE id=1) AS paused,
                       (SELECT COALESCE(SUM(price),0) FROM recap_orders WHERE charge IS NOT NULL)
                         + (SELECT COALESCE(SUM(price),0) FROM recap_adjustments)
                         + (SELECT COALESCE(SUM(price),0) FROM recap_refunds)
                         + COALESCE(SUM(p.price),0) AS gross,
                       (SELECT COALESCE(SUM(price),0) FROM recap_orders WHERE charge IS NOT NULL AND refunded=1)
                         + (SELECT COALESCE(SUM(price),0) FROM recap_adjustments WHERE refunded=1)
                         + (SELECT COALESCE(SUM(price),0) FROM recap_refunds) AS returned,
                       (SELECT COUNT(*) FROM recap_orders WHERE charge IS NOT NULL) AS subscriptions,
                       (SELECT COUNT(DISTINCT owner) FROM recap_orders WHERE charge IS NOT NULL AND refunded=0
                         AND expires>unixepoch() AND expires<=unixepoch()+2592000) AS active,
                       (SELECT COUNT(*) FROM recap_orders WHERE charge IS NOT NULL AND refunded=1)
                         + (SELECT COUNT(*) FROM recap_adjustments WHERE refunded=1)
                         + (SELECT COUNT(*) FROM recap_refunds) AS refunds,
                       (SELECT COUNT(*) FROM recap_usage WHERE created>=unixepoch()/86400*86400
                         AND kind IN ('summary','question') AND delta<0 AND plan_id NOT IN ('free','gift')) AS paid,
                       (SELECT COUNT(*) FROM recap_usage WHERE created>=unixepoch()/86400*86400
                         AND plan_id IN ('free','gift')
                         AND (kind='bonus' OR (kind IN ('summary','question') AND delta<0))) AS free,
                       COUNT(*) AS pending
                """ + PENDING_PAYMENTS, (rs, row) -> new Summary(missing.isEmpty(), rs.getBoolean("paused"),
                rs.getLong("gross"), rs.getLong("returned"), rs.getLong("gross") - rs.getLong("returned"),
                rs.getLong("subscriptions"), rs.getLong("active"), rs.getLong("refunds"),
                rs.getLong("paid"), rs.getLong("free"), reserveUsd(credits), credits,
                USD_PER_CREDIT.toPlainString(), rs.getLong("pending"), paidPlans, missing));
        String username = usernameExpression("recap_orders.owner");
        var args = new ArrayList<Object>();
        String where = conditions(filter, "username", true, args);
        String source = """
                FROM (SELECT admin_ref, owner, remaining, quota, expires, compensations, created, price, plan_id,
                       COALESCE(charge<>contract_charge,0) renewal, %s username, %s has_spend,
                       CASE WHEN refunded=1 THEN 'REFUNDED' WHEN expires>unixepoch()+2592000 THEN 'QUEUED'
                            WHEN expires>unixepoch() THEN 'ACTIVE' ELSE 'EXPIRED' END AS status
                      FROM recap_orders WHERE charge IS NOT NULL) WHERE 1=1
                """.formatted(username, HAS_SPEND) + where;
        long total = where.isEmpty() ? summary.subscriptions()
                : db.queryForObject("SELECT COUNT(*) " + source, Long.class, args.toArray());
        args.add(size);
        args.add((long) page * size);
        var entries = db.query("SELECT * " + source + " ORDER BY created DESC, expires DESC, admin_ref LIMIT ? OFFSET ?",
                (rs, row) -> new Order(rs.getString("admin_ref"), rs.getLong("owner"), rs.getInt("remaining"),
                        rs.getInt("quota"), rs.getLong("expires"), rs.getString("status"), rs.getInt("compensations"),
                        rs.getInt("compensations"), rs.getString("username"), rs.getLong("created"), rs.getInt("price"),
                        rs.getString("plan_id"), rs.getBoolean("renewal"), rs.getBoolean("has_spend")), args.toArray());
        return new Overview(summary, new Page<>(entries, page, size, (total + size - 1) / size, total));
    }

    @GetMapping("/api/stars/payment-review")
    @ResponseBody
    @Transactional(readOnly = true)
    public Page<PaymentReview> paymentReview(@AuthenticationPrincipal DashboardUserDetails principal,
                                             LedgerFilter filter,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = "20") int size) {
        requireOwner(principal);
        pageArgs(page, size);
        var args = new ArrayList<Object>();
        String payments = """
                FROM (SELECT p.charge,p.owner,p.price,p.created,q.retry_after,p.kind,%s username,
                             q.charge IS NOT NULL approved
                      FROM recap_refundable p LEFT JOIN recap_refund_approvals q ON q.charge=p.charge)
                WHERE 1=1
                """.formatted(usernameExpression("p.owner"));
        if (filter.owner() == null && (filter.username() == null || filter.username().isBlank())) {
            payments += " AND (kind='review' OR approved)";
        }
        if (filter.plan() != null) throw new IllegalArgumentException("Payments have no plan filter");
        payments += conditions(filter, "username", false, args);
        long total = db.queryForObject("SELECT COUNT(*) " + payments, Long.class, args.toArray());
        args.add(size);
        args.add((long) page * size);
        var entries = db.query("SELECT * " + payments + " ORDER BY created DESC,charge LIMIT ? OFFSET ?",
                (rs, row) -> new PaymentReview(rs.getString(1), rs.getString(2),
                        rs.getInt(3), rs.getString(4) == null ? null : rs.getLong(4),
                        rs.getString(5) == null ? null : rs.getLong(5), rs.getString(6), rs.getString(7)),
                args.toArray());
        return new Page<>(entries, page, size, (total + size - 1) / size, total);
    }

    public record RefundRequest(long owner, String charge, int price) { }

    @PostMapping("/api/stars/refund")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> refund(@AuthenticationPrincipal DashboardUserDetails principal,
                                       @RequestBody RefundRequest request) {
        requireOwner(principal);
        if (request.price() <= 0 || request.charge() == null || request.charge().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        int queued = db.update("""
                INSERT INTO recap_refund_approvals(charge,owner,price,payload,kind,actor)
                SELECT charge,owner,price,payload,kind,? FROM recap_refundable
                WHERE owner=? AND price=? AND charge=? ON CONFLICT(charge) DO NOTHING
                """, actor(principal), owner(request.owner()), request.price(), request.charge());
        return queued == 1 ? ResponseEntity.noContent().build() : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    private long prepaidCredits() {
        Long balances = db.queryForObject("""
                SELECT COALESCE(SUM(remaining),0) FROM recap_orders
                WHERE charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                """, Long.class);
        Long holds = db.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(a.points-a.revoked,j.cost)),0) FROM recap_jobs j
                LEFT JOIN recap_job_allocations a ON a.job_id=j.id
                JOIN recap_orders o ON o.id=COALESCE(a.order_id,j.order_id)
                WHERE o.charge IS NOT NULL AND o.refunded=0 AND o.expires>unixepoch()
                """, Long.class);
        return Math.max(0, balances == null ? 0 : balances) + Math.max(0, holds == null ? 0 : holds);
    }

    private String reserveUsd(long credits) {
        return USD_PER_CREDIT.multiply(BigDecimal.valueOf(credits))
                .setScale(2, RoundingMode.CEILING).toPlainString();
    }

    @GetMapping("/api/stars/rights")
    @ResponseBody
    @Transactional(readOnly = true)
    public Page<Balance> rights(@AuthenticationPrincipal DashboardUserDetails principal,
                               @RequestParam(required = false) Long owner,
                               @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "20") int size) {
        requireOwner(principal);
        pageArgs(page, size);
        long filter = owner == null ? 0 : owner(owner);
        String union = """
                SELECT f.owner,'free' source,'free' plan_id,
                       CASE WHEN f.expires>unixepoch() THEN f.expires ELSE 0 END expires,
                       CASE WHEN f.expires=0 OR f.expires>unixepoch() THEN f.remaining
                            WHEN p.enabled=0 THEN 0 ELSE COALESCE(o.quota,p.quota) END remaining,
                       CASE WHEN f.expires=0 OR f.expires>unixepoch() THEN f.quota
                            WHEN p.enabled=0 THEN 0 ELSE COALESCE(o.quota,p.quota) END quota,
                       CASE WHEN f.expires>unixepoch() THEN 'ACTIVE' ELSE 'READY' END status,
                       NULL grant_id,NULL order_ref
                FROM recap_free f JOIN recap_plans p ON p.id='free'
                LEFT JOIN recap_overrides o ON o.owner=f.owner AND o.plan_id=p.id
                WHERE (?=0 OR f.owner=?)
                UNION ALL
                SELECT owner,'paid',COALESCE(plan_id,'legacy'),expires,remaining,quota,
                       CASE WHEN expires>unixepoch()+2592000 THEN 'QUEUED' ELSE 'ACTIVE' END,NULL,admin_ref
                FROM recap_orders WHERE charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND (?=0 OR owner=?)
                UNION ALL
                SELECT owner,CASE WHEN plan_id='compensation' OR EXISTS(SELECT 1 FROM recap_compensation_awards a WHERE a.grant_id=recap_grants.id) THEN 'compensation' ELSE 'gift' END,plan_id,expires,remaining,quota,
                       CASE WHEN expires>unixepoch() THEN 'ACTIVE' ELSE 'EXPIRED' END,id,NULL
                FROM recap_grants WHERE revoked=0 AND expires>unixepoch() AND (?=0 OR owner=?)
                UNION ALL
                SELECT owner,'premium','premium',0,0,0,'ACTIVE',NULL,NULL
                FROM export_premium WHERE history_access=1 AND (?=0 OR owner=?)
                """;
        Long total = db.queryForObject("SELECT COUNT(*) FROM (" + union + ")", Long.class,
                filter, filter, filter, filter, filter, filter, filter, filter);
        List<Balance> rows = db.query("""
                SELECT rights.*, (SELECT username FROM bot_users u WHERE u.bot_user_id=rights.owner) username,
                       EXISTS(SELECT 1 FROM export_premium p WHERE p.owner=rights.owner AND p.history_access=1) lifetime_premium,
                       EXISTS(SELECT 1 FROM recap_grants g WHERE g.id=rights.grant_id AND g.full_history=1) temporary_premium
                FROM (%s) rights ORDER BY owner,source,expires,grant_id,order_ref LIMIT ? OFFSET ?
                """.formatted(union),
                (rs, row) -> new Balance(rs.getLong("owner"), rs.getString("source"), rs.getString("plan_id"),
                        rs.getLong("expires"), rs.getInt("remaining"), rs.getInt("quota"), rs.getString("status"),
                        rs.getString("grant_id"), rs.getString("order_ref"),
                        rs.getBoolean("lifetime_premium"), rs.getBoolean("temporary_premium"), rs.getString("username")),
                filter, filter, filter, filter, filter, filter, filter, filter, size,
                (long) page * size);
        long count = total == null ? 0 : total;
        return new Page<>(rows, page, size, (count + size - 1) / size, count);
    }

    public record Account(long spentCredits, long spentFree, long remainingCredits, long remainingFree,
                          boolean legacyBlocksOtherCredits) { }

    @GetMapping("/api/stars/account")
    @ResponseBody
    public Account account(@AuthenticationPrincipal DashboardUserDetails principal, @RequestParam long owner) {
        requireOwner(principal);
        // Match RecapPasses.activeOrder: a legacy pass is used alone, otherwise combine overlapping plans.
        return db.queryForObject("""
                WITH who(uid) AS (VALUES (?)),
                paid AS (SELECT id,remaining,plan_id,expires FROM recap_orders,who WHERE owner=uid
                         AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()),
                current_pass AS (SELECT * FROM paid WHERE expires<=unixepoch()+2592000 ORDER BY expires,id),
                gift AS (SELECT remaining FROM recap_grants,who WHERE owner=uid AND revoked=0
                         AND expires>unixepoch()),
                spend AS (SELECT COALESCE(SUM(-delta) FILTER (WHERE plan_id!='free'),0) credits,
                                 COALESCE(SUM(-delta) FILTER (WHERE plan_id='free'),0) calls
                          FROM recap_usage,who WHERE owner=uid AND kind IN ('summary','question')
                          AND delta<0 AND created>=unixepoch('now','-12 months'))
                SELECT credits,calls,
                       COALESCE((SELECT CASE WHEN plan_id IS NULL THEN remaining END
                                 FROM current_pass ORDER BY expires,id LIMIT 1),
                                COALESCE((SELECT SUM(remaining) FROM current_pass WHERE plan_id IS NOT NULL),0)
                                + COALESCE((SELECT SUM(remaining) FROM gift),0)),
                       CASE WHEN p.enabled=0 THEN 0
                            WHEN f.expires=0 OR f.expires>unixepoch() THEN f.remaining
                            ELSE COALESCE(o.quota,p.quota) END,
                       COALESCE((SELECT plan_id IS NULL FROM current_pass ORDER BY expires,id LIMIT 1),0)
                FROM spend,who JOIN recap_plans p ON p.id='free'
                LEFT JOIN recap_free f ON f.owner=uid
                LEFT JOIN recap_overrides o ON o.owner=uid AND o.plan_id=p.id
                """, (rs, i) -> new Account(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getBoolean(5)), owner(owner));
    }

    @GetMapping("/api/stars/usage")
    @ResponseBody
    @Transactional(readOnly = true)
    public Page<Usage> usage(@AuthenticationPrincipal DashboardUserDetails principal, LedgerFilter filter,
                             @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        requireOwner(principal);
        pageArgs(page, size);
        String username = usernameExpression("recap_usage.owner");
        var args = new ArrayList<Object>();
        String where = " WHERE 1=1" + conditions(filter, username, false, args);
        long count = db.queryForObject("SELECT COUNT(*) FROM recap_usage" + where, Long.class, args.toArray());
        args.add(size);
        args.add((long) page * size);
        List<Usage> rows = db.query("""
                SELECT id,owner,created,kind,plan_id,delta,bytes,tokens,cached,output,actor,reason,
                       %s username
                FROM recap_usage""".formatted(username) + where + " ORDER BY created DESC,id DESC LIMIT ? OFFSET ?",
                (rs, row) -> new Usage(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getInt(10),
                rs.getString(11), rs.getString(12), rs.getString(13)), args.toArray());
        return new Page<>(rows, page, size, (count + size - 1) / size, count);
    }

    @GetMapping("/api/stars/plans")
    @ResponseBody
    @Transactional(readOnly = true)
    public List<Plan> plans(@AuthenticationPrincipal DashboardUserDetails principal) {
        requireOwner(principal);
        return db.query("SELECT id,price,quota,enabled,revision,schedule_limit FROM recap_plans ORDER BY price,id",
                (rs, row) -> plan(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getBoolean(4), rs.getInt(5), rs.getInt(6)));
    }

    private Plan plan(String id, int price, int quota, boolean active, int revision, int scheduleLimit) {
        BigDecimal unit = "free".equals(id) ? USD_PER_FREE_SUMMARY : USD_PER_CREDIT;
        return new Plan(id, price, quota, active, revision, scheduleLimit,
                unit.multiply(BigDecimal.valueOf(quota)).setScale(2, RoundingMode.CEILING).toPlainString(),
                USD_PER_STAR.multiply(BigDecimal.valueOf(price)).setScale(2, RoundingMode.HALF_UP).toPlainString());
    }

    @GetMapping("/api/stars/overrides")
    @ResponseBody
    @Transactional(readOnly = true)
    public List<Override> overrides(@AuthenticationPrincipal DashboardUserDetails principal,
                                    @RequestParam long owner) {
        requireOwner(principal);
        owner(owner);
        return db.query("SELECT owner,plan_id,quota FROM recap_overrides WHERE owner=? ORDER BY plan_id",
                (rs, row) -> new Override(rs.getLong(1), rs.getString(2), rs.getInt(3)), owner);
    }

    public record BalanceChange(long owner, String source, String planId, long expires, String grantId, String orderRef,
                                String operation, int amount, int expectedRemaining, String reason) { }

    @PostMapping("/api/stars/balance")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> balance(@AuthenticationPrincipal DashboardUserDetails principal,
                                        @RequestBody BalanceChange request) {
        requireOwner(principal);
        long user = owner(request.owner());
        String why = reason(request.reason());
        if (request.amount() < 0 || request.expectedRemaining() < 0 || request.operation() == null
                || !List.of("add", "subtract", "set").contains(request.operation())
                || request.source() == null || !List.of("free", "paid", "gift").contains(request.source())) {
            throw new IllegalArgumentException("Invalid balance operation");
        }
        String source = request.source();
        String planId = source.equals("free") ? "free" : request.planId();
        if (planId == null || planId.isBlank() || planId.length() > 40) throw new IllegalArgumentException("Invalid plan");
        reserveWriter();
        String orderId = null;
        Integer quota;
        if (source.equals("free")) {
            quota = db.query("SELECT quota FROM recap_free WHERE owner=?", (rs, row) -> rs.getInt(1), user)
                    .stream().findFirst().orElseGet(() -> db.queryForObject(
                            "SELECT quota FROM recap_plans WHERE id='free'", Integer.class));
        } else if (source.equals("paid")) {
            // Older clients omit the reference. Resolve only an unambiguous period before writing.
            record Period(String id, int quota) { }
            var matches = db.query("""
                SELECT id,quota FROM recap_orders WHERE owner=? AND COALESCE(plan_id,'legacy')=? AND expires=?
                  AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                  AND (? IS NULL OR admin_ref=?) LIMIT 2
                """, (rs, row) -> new Period(rs.getString(1), rs.getInt(2)),
                    user, planId, request.expires(), request.orderRef(), request.orderRef());
            if (matches.size() != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
            orderId = matches.getFirst().id();
            quota = matches.getFirst().quota();
        } else {
            quota = db.query("SELECT quota FROM recap_grants WHERE id=? AND owner=? AND revoked=0 AND plan_id<>'compensation' AND NOT EXISTS (SELECT 1 FROM recap_compensation_awards a WHERE a.grant_id=recap_grants.id)",
                    (rs, row) -> rs.getInt(1), request.grantId(), user).stream().findFirst().orElse(null);
        }
        if (quota == null) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        int old = request.expectedRemaining();
        int next = switch (request.operation()) {
            case "add" -> Math.addExact(old, request.amount());
            case "subtract" -> old - request.amount();
            default -> request.amount();
        };
        if (next < 0 || next > 10000) throw new IllegalArgumentException("Balance exceeds limit");
        if (source.equals("free") && request.expectedRemaining() == 0
                && db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_free WHERE owner=?)", Boolean.class, user) == false) {
            int inserted = db.update("""
                    INSERT INTO recap_free(owner,expires,quota,remaining) VALUES(?,0,?,?)
                    ON CONFLICT(owner) DO NOTHING
                    """, user, quota, next);
            if (inserted == 1) {
                audit(user, "admin_" + request.operation(), planId, next, actor(principal), why);
                return ResponseEntity.noContent().build();
            }
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        int changed = switch (source) {
            case "free" -> db.update("""
                    UPDATE recap_free SET remaining=?,quota=MAX(?,CASE WHEN expires>0 AND expires<=unixepoch()
                        THEN ? ELSE quota END),expires=CASE WHEN expires>unixepoch() THEN expires ELSE 0 END
                    WHERE owner=? AND CASE WHEN expires>unixepoch() THEN expires ELSE 0 END=?
                      AND CASE WHEN expires=0 OR expires>unixepoch() THEN remaining ELSE
                        (SELECT CASE WHEN p.enabled=0 THEN 0 ELSE COALESCE(o.quota,p.quota) END FROM recap_plans p
                         LEFT JOIN recap_overrides o ON o.plan_id=p.id AND o.owner=recap_free.owner
                         WHERE p.id='free') END=?
                    """, next, next, old, user, request.expires(), old);
            case "paid" -> db.update("""
                    UPDATE recap_orders SET remaining=? WHERE id=? AND owner=? AND COALESCE(plan_id,'legacy')=? AND expires=?
                      AND remaining=? AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch()
                    """, next, orderId, user, planId, request.expires(), old);
            case "gift" -> db.update("""
                    UPDATE recap_grants SET remaining=?,quota=MAX(quota,?) WHERE id=? AND owner=? AND remaining=?
                      AND revoked=0 AND expires>unixepoch() AND plan_id<>'compensation'
                      AND NOT EXISTS (SELECT 1 FROM recap_compensation_awards a WHERE a.grant_id=recap_grants.id)
                    """, next, next, request.grantId(), user, old);
            default -> 0;
        };
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        audit(user, "admin_" + request.operation(), planId, next - old, actor(principal), why);
        return ResponseEntity.noContent().build();
    }

    public record OverrideChange(long owner, String planId, Integer quota, boolean reset, String reason) { }

    @PostMapping("/api/stars/override")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> override(@AuthenticationPrincipal DashboardUserDetails principal,
                                         @RequestBody OverrideChange request) {
        requireOwner(principal);
        long user = owner(request.owner());
        reserveWriter();
        String planId = validPlan(request.planId());
        String why = reason(request.reason());
        Integer previous = db.query("SELECT quota FROM recap_overrides WHERE owner=? AND plan_id=?",
                (rs, row) -> rs.getInt(1), user, planId).stream().findFirst().orElse(null);
        if (request.reset()) {
            if (previous == null || db.update("DELETE FROM recap_overrides WHERE owner=? AND plan_id=?", user, planId) != 1) {
                return ResponseEntity.status(HttpStatus.CONFLICT).build();
            }
            audit(user, "override_reset", planId, -previous, actor(principal), why);
            return ResponseEntity.noContent().build();
        }
        if (request.quota() == null || request.quota() < 0 || request.quota() > 10000) {
            throw new IllegalArgumentException("Invalid override quota");
        }
        int changed = db.update("""
                INSERT INTO recap_overrides(owner,plan_id,quota) VALUES(?,?,?)
                ON CONFLICT(owner,plan_id) DO UPDATE SET quota=excluded.quota
                """, user, planId, request.quota());
        audit(user, "override_set", planId, request.quota() - (previous == null ? 0 : previous), actor(principal), why);
        return changed == 1 ? ResponseEntity.noContent().build() : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    public record PremiumChange(long owner, Boolean enabled) { }

    @PostMapping("/api/stars/premium")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> premium(@AuthenticationPrincipal DashboardUserDetails principal,
                                        @RequestBody PremiumChange request) {
        requireOwner(principal);
        long user = owner(request.owner());
        if (user > (1L << 52) - 1 || request.enabled() == null) {
            throw new IllegalArgumentException("Invalid Telegram ID or premium state");
        }
        int changed = request.enabled()
                ? db.update("INSERT INTO export_premium(owner,actor) VALUES (?,?) ON CONFLICT(owner) DO UPDATE SET history_access=1 WHERE history_access=0",
                        user, actor(principal))
                : db.update("UPDATE export_premium SET history_access=0 WHERE owner=? AND history_access=1", user);
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        audit(user, request.enabled() ? "premium_grant" : "premium_revoke", "premium", 0, actor(principal), "");
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/stars/god-mode")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> godMode(@AuthenticationPrincipal DashboardUserDetails principal,
                                       @RequestBody PremiumChange request) {
        requireOwner(principal);
        long user = owner(request.owner());
        if (user > (1L << 52) - 1 || request.enabled() == null) {
            throw new IllegalArgumentException("Invalid Telegram ID or god mode state");
        }
        int changed = request.enabled()
                ? db.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES (?,?,1,0) ON CONFLICT(owner) DO UPDATE SET god_mode=1 WHERE god_mode=0",
                        user, actor(principal))
                : db.update("UPDATE export_premium SET god_mode=0 WHERE owner=? AND god_mode=1", user);
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        if (!request.enabled()) subscriptions.reconcileAfterGodRevocation(user);
        audit(user, request.enabled() ? "god_grant" : "god_revoke", "god", 0, actor(principal), "");
        return ResponseEntity.noContent().build();
    }

    public record Gift(long owner, String planId, int quota, int days, String reason, Boolean fullHistory) {
        public Gift(long owner, String planId, int quota, int days, String reason) {
            this(owner, planId, quota, days, reason, null);
        }
    }

    @PostMapping("/api/stars/gift")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> gift(@AuthenticationPrincipal DashboardUserDetails principal,
                                     @RequestBody Gift request,
                                     @RequestHeader(name = "Idempotency-Key", required = false) String requestId) {
        requireOwner(principal);
        long user = owner(request.owner());
        reserveWriter();
        String planId = validPlan(request.planId());
        int minimum = Boolean.TRUE.equals(request.fullHistory()) ? 0 : 1;
        if ("free".equals(planId) || request.quota() < minimum || request.quota() > 10000 || request.days() < 1 || request.days() > 3650) {
            throw new IllegalArgumentException("Invalid gift quota or duration");
        }
        String why = reason(request.reason());
        // The general Redis reservation is temporary and may fail open. Persist
        // the same intent as the grant's existing primary key, in the audit transaction.
        String id = requestId == null || requestId.isBlank() ? UUID.randomUUID().toString()
                : UUID.nameUUIDFromBytes(("dashboard-gift:" + requestId).getBytes(StandardCharsets.UTF_8)).toString();
        int changed = db.update("""
                INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history)
                VALUES(?,?,unixepoch()+?*86400,?,?,?,0,?) ON CONFLICT(id) DO NOTHING
                """, id, user, request.days(), request.quota(), request.quota(), planId,
                !Boolean.FALSE.equals(request.fullHistory()));
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        audit(user, "gift", planId, request.quota(), actor(principal), why);
        return ResponseEntity.noContent().build();
    }

    public record GiftRevoke(long owner, String grantId, String reason) { }

    @PostMapping("/api/stars/gift/revoke")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> revokeGift(@AuthenticationPrincipal DashboardUserDetails principal,
                                            @RequestBody GiftRevoke request) {
        requireOwner(principal);
        long user = owner(request.owner());
        String why = reason(request.reason());
        if (request.grantId() == null || request.grantId().isBlank() || request.grantId().length() > 100) {
            throw new IllegalArgumentException("Invalid grant");
        }
        reserveWriter();
        List<String> plans = db.query("SELECT plan_id FROM recap_grants WHERE id=? AND owner=?",
                (rs, row) -> rs.getString(1), request.grantId(), user);
        int changed = db.update("""
                UPDATE recap_grants SET revoked=1 WHERE id=? AND owner=? AND revoked=0
                  AND plan_id<>'compensation'
                  AND NOT EXISTS (SELECT 1 FROM recap_compensation_awards a WHERE a.grant_id=recap_grants.id)
                """, request.grantId(), user);
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        audit(user, "gift_revoke", plans.getFirst(), 0, actor(principal), why);
        return ResponseEntity.noContent().build();
    }

    public record PlanChange(int price, int quota, boolean enabled, int revision, Integer scheduleLimit, String reason) { }

    @PostMapping("/api/stars/plans/{id}")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> updatePlan(@AuthenticationPrincipal DashboardUserDetails principal,
                                           @PathVariable String id, @RequestBody PlanChange request) {
        requireOwner(principal);
        reserveWriter();
        String planId = validPlan(id);
        String why = request.reason() == null || request.reason().isBlank() ? "" : reason(request.reason());
        if (request.price() < 0 || request.price() > 10000 || request.quota() < 1 || request.quota() > 10000
                || request.revision() < 1 || !economicsValid(planId, request.price(), request.quota())) {
            throw new IllegalArgumentException("Plan violates limits or reserve policy");
        }
        List<Map<String, Object>> old = db.queryForList("SELECT price,quota,enabled,schedule_limit FROM recap_plans WHERE id=? AND revision=?",
                planId, request.revision());
        if (old.isEmpty()) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        int oldLimit = ((Number) old.getFirst().get("schedule_limit")).intValue();
        int limit = request.scheduleLimit() == null ? oldLimit : request.scheduleLimit();
        if (limit < 1 || limit > 100 || ("pro".equals(planId) && request.enabled())) {
            throw new IllegalArgumentException("Invalid schedule limit or retired plan");
        }
        // Validate the proposed price as well as the limit under the same SQLite writer lock.
        if (("free".equals(planId) || request.enabled()) && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM recap_plans
                    WHERE id<>? AND (id='free' OR enabled=1)
                      AND ((price<? AND schedule_limit>?) OR (price>? AND schedule_limit<?)))
                """, Boolean.class, planId, request.price(), limit, request.price(), limit))) {
            throw new IllegalArgumentException("Schedule limits must not decrease with price");
        }
        int oldQuota = ((Number) old.getFirst().get("quota")).intValue();
        int oldPrice = ((Number) old.getFirst().get("price")).intValue();
        boolean oldEnabled = ((Number) old.getFirst().get("enabled")).intValue() != 0;
        int changed = db.update("""
                UPDATE recap_plans SET price=?,quota=?,enabled=?,schedule_limit=?,revision=revision+1
                WHERE id=? AND revision=?
                """, request.price(), request.quota(), request.enabled() ? 1 : 0, limit, planId, request.revision());
        if (changed != 1) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        String details = "schedules " + oldLimit + "->" + limit + "; price " + oldPrice + "->" + request.price() + "; quota " + oldQuota + "->"
                + request.quota() + "; enabled " + oldEnabled + "->" + request.enabled() + "; " + why;
        if (!request.enabled() && !"free".equals(planId) && !hasPaidPlans()) {
            db.update("UPDATE recap_sales SET paused=1 WHERE id=1");
        }
        audit(0, "plan_update", planId, request.quota() - oldQuota, actor(principal), details);
        return ResponseEntity.noContent().build();
    }

    private boolean economicsValid(String planId, int price, int quota) {
        if ("free".equals(planId)) return price == 0;
        if (price == 0) return false;
        BigDecimal reserve = USD_PER_CREDIT.multiply(BigDecimal.valueOf(quota));
        BigDecimal revenue = USD_PER_STAR.multiply(BigDecimal.valueOf(price));
        return revenue.compareTo(reserve.multiply(BigDecimal.valueOf(2))) >= 0;
    }

    // A WAL snapshot cannot be upgraded if another connection commits after our first read.
    private void reserveWriter() {
        db.update("UPDATE recap_plans SET quota=quota WHERE 0");
    }

    private String validPlan(String id) {
        if (id == null || id.isBlank() || id.length() > 40
                || !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM recap_plans WHERE id=?)",
                Boolean.class, id))) throw new IllegalArgumentException("Unknown plan");
        return id;
    }

    private void audit(long user, String kind, String planId, int delta, String actor, String reason) {
        db.update("""
                INSERT INTO recap_usage(owner,kind,plan_id,delta,actor,reason)
                VALUES(?,?,?,?,?,?)
                """, user, kind, planId, delta, actor, reason);
    }

    private boolean hasPaidPlans() {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM recap_plans WHERE enabled=1 AND price>0)", Boolean.class));
    }

    @PostMapping("/api/stars/sales")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> sales(@AuthenticationPrincipal DashboardUserDetails principal,
                                      @RequestBody Map<String, Object> input) {
        requireOwner(principal);
        if (input.size() != 1 || !(input.get("paused") instanceof Boolean paused)) {
            return ResponseEntity.badRequest().build();
        }
        reserveWriter();
        if (!paused && (!missing.isEmpty() || !hasPaidPlans())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        int count = db.update("UPDATE recap_sales SET paused=? WHERE id=1", paused ? 1 : 0);
        if (count == 1) audit(0, paused ? "sales_paused" : "sales_resumed", "all", 0,
                actor(principal), "Sales switch changed in dashboard");
        return changed(count);
    }

    @PostMapping("/api/stars/{id}/compensate")
    @ResponseBody
    @Transactional
    public ResponseEntity<Void> compensate(@AuthenticationPrincipal DashboardUserDetails principal,
                                          @PathVariable String id, @RequestBody Map<String, Object> input) {
        requireOwner(principal);
        if (!id.matches("[0-9a-f]{32}") || input.size() != 2
                || !(input.get("remaining") instanceof Integer remaining) || remaining < 0
                || !(input.get("version") instanceof Integer version) || version < 0) {
            return ResponseEntity.badRequest().build();
        }
        int changed = db.update("""
                UPDATE recap_orders SET remaining=remaining+1, compensations=compensations+1
                WHERE admin_ref=? AND remaining=? AND %s
                    AND compensations=? AND compensations<5
                    AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch() AND expires<=unixepoch()+2592000
                """.formatted(HAS_SPEND), id, remaining, version);
        if (changed == 1) {
            var details = db.query("SELECT owner,COALESCE(plan_id,'legacy') FROM recap_orders WHERE admin_ref=?",
                    (rs, row) -> Map.entry(rs.getLong(1), rs.getString(2)), id).getFirst();
            audit(details.getKey(), "compensation", details.getValue(), 1, actor(principal),
                    "Existing pass compensation");
        }
        return changed(changed);
    }

    private ResponseEntity<Void> changed(int count) {
        return count == 1 ? ResponseEntity.noContent().build() : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Void> unreadable() {
        return ResponseEntity.badRequest().build();
    }
}
