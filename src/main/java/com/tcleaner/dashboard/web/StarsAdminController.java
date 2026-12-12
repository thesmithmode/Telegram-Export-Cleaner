package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;

/** DashboardSecurityConfig enforces ADMIN and session CSRF on these routes. */
@Controller
@RequestMapping("/dashboard")
public class StarsAdminController {
    private final JdbcTemplate db;
    private final boolean enabled;

    public StarsAdminController(JdbcTemplate db, AiVault vault,
            @Value("${RECAP_STARS_CONFIG:}") String config) {
        this.db = db;
        this.enabled = !config.isBlank() && vault.enabled();
    }

    private void requireOwner(DashboardUserDetails principal) {
        if (principal == null || principal.getDashboardRole() != DashboardRole.ADMIN) {
            throw new AccessDeniedException("Доступ запрещён");
        }
    }

    @GetMapping("/stars")
    public String page(@AuthenticationPrincipal DashboardUserDetails principal) {
        requireOwner(principal);
        return "dashboard/stars";
    }

    public record Summary(boolean enabled, boolean salesPaused, long grossStars, long refundedStars, long netStars,
                          long subscriptions, long activeSubscriptions, long refunds, long paidToday, long freeToday) { }
    public record Order(String id, long owner, int remaining, int quota, long expires, String status,
                        int version, int compensations) { }
    public record Page(List<Order> content, int number, int size, long totalPages, long totalElements) { }
    public record Overview(Summary summary, Page orders) { }

    @GetMapping("/api/stars")
    @ResponseBody
    @Transactional(readOnly = true)
    public Overview overview(@AuthenticationPrincipal DashboardUserDetails principal,
                             @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        requireOwner(principal);
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("Invalid pagination");
        }
        var summary = db.queryForObject("""
                SELECT (SELECT paused FROM recap_sales WHERE id=1) AS paused,
                       COALESCE(SUM(price),0) AS gross,
                       COALESCE(SUM(CASE WHEN refunded=1 THEN price ELSE 0 END),0) AS returned,
                       COUNT(*) AS subscriptions,
                       COUNT(CASE WHEN refunded=0 AND expires>unixepoch() AND expires<=unixepoch()+2592000 THEN 1 END) AS active,
                       COUNT(CASE WHEN refunded=1 THEN 1 END) AS refunds,
                       COALESCE(SUM(CASE WHEN paid_day=unixepoch()/86400 THEN paid_today ELSE 0 END),0) AS paid,
                       (SELECT COALESCE(SUM(used),0) FROM recap_free_day WHERE day=unixepoch()/86400) AS free
                FROM recap_orders WHERE charge IS NOT NULL
                """, (rs, row) -> new Summary(enabled, rs.getBoolean("paused"),
                rs.getLong("gross"), rs.getLong("returned"), rs.getLong("gross") - rs.getLong("returned"),
                rs.getLong("subscriptions"), rs.getLong("active"), rs.getLong("refunds"),
                rs.getLong("paid"), rs.getLong("free")));
        var entries = db.query("""
                SELECT admin_ref, owner, remaining, quota, expires, compensations,
                       CASE WHEN refunded=1 THEN 'REFUNDED' WHEN expires>unixepoch()+2592000 THEN 'QUEUED'
                            WHEN expires>unixepoch() THEN 'ACTIVE'
                            ELSE 'EXPIRED' END AS status
                FROM recap_orders WHERE charge IS NOT NULL
                ORDER BY expires DESC, admin_ref LIMIT ? OFFSET ?
                """, (rs, row) -> new Order(rs.getString("admin_ref"), rs.getLong("owner"),
                rs.getInt("remaining"), rs.getInt("quota"), rs.getLong("expires"), rs.getString("status"),
                rs.getInt("compensations"), rs.getInt("compensations")), size, (long) page * size);
        long total = summary.subscriptions();
        return new Overview(summary, new Page(entries, page, size, (total + size - 1) / size, total));
    }

    @PostMapping("/api/stars/sales")
    public ResponseEntity<Void> sales(@AuthenticationPrincipal DashboardUserDetails principal,
                                      @RequestBody Map<String, Object> input) {
        requireOwner(principal);
        if (input.size() != 1 || !(input.get("paused") instanceof Boolean paused)) {
            return ResponseEntity.badRequest().build();
        }
        return changed(db.update("UPDATE recap_sales SET paused=? WHERE id=1", paused ? 1 : 0));
    }

    @PostMapping("/api/stars/{id}/compensate")
    public ResponseEntity<Void> compensate(@AuthenticationPrincipal DashboardUserDetails principal,
                                          @PathVariable String id, @RequestBody Map<String, Object> input) {
        requireOwner(principal);
        if (!id.matches("[0-9a-f]{32}") || input.size() != 2
                || !(input.get("remaining") instanceof Integer remaining) || remaining < 0
                || !(input.get("version") instanceof Integer version) || version < 0) {
            return ResponseEntity.badRequest().build();
        }
        // The lifetime grant count doubles as a monotonic revision: spending the restored
        // attempt cannot make an earlier request valid again.
        return changed(db.update("""
                UPDATE recap_orders SET remaining=remaining+1, compensations=compensations+1
                WHERE admin_ref=? AND remaining=? AND remaining<quota
                    AND compensations=? AND compensations<5
                    AND charge IS NOT NULL AND refunded=0 AND expires>unixepoch() AND expires<=unixepoch()+2592000
                """, id, remaining, version));
    }

    private ResponseEntity<Void> changed(int count) {
        return count == 1 ? ResponseEntity.noContent().build() : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Void> unreadable() {
        return ResponseEntity.badRequest().build();
    }
}
