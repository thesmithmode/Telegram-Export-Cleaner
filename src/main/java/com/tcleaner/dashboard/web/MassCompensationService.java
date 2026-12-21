package com.tcleaner.dashboard.web;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Resolves paid periods conservatively; ambiguous payment histories cannot be issued. */
@Service
public class MassCompensationService {
    private static final long PERIOD = 2_592_000;
    private final JdbcTemplate db;
    public MassCompensationService(JdbcTemplate db) { this.db = db; }
    public record Request(String incident, long start, long end) { }
    public record Award(long owner, String username, long amount) { }
    public record Warning(long owner, String username, String reason) { }
    public record Preview(List<Award> awards, List<Warning> warnings) { }
    public record Incident(String id, long start, long end, String actor, long created, long recipients, long amount) { }
    public List<Incident> history() {
        return db.query("""
                SELECT i.id,i.starts,i.ends,i.actor,i.created,COUNT(a.owner),COALESCE(SUM(a.amount),0)
                FROM recap_compensation_incidents i LEFT JOIN recap_compensation_awards a ON a.incident_id=i.id
                GROUP BY i.id ORDER BY i.created DESC,i.id DESC LIMIT 100
                """, (rs, n) -> new Incident(rs.getString(1), rs.getLong(2), rs.getLong(3),
                rs.getString(4), rs.getLong(5), rs.getLong(6), rs.getLong(7)));
    }
    private record Order(String id, long owner, long start, long end, int quota, String contract,
                         String charge, String replaces, boolean adjusted, String username) { }

    public Preview preview(Request request) {
        validate(request);
        boolean hasGodFlag = db.queryForList("PRAGMA table_info(export_premium)").stream()
                .anyMatch(column -> "god_mode".equals(column.get("name")));
        String godFilter = hasGodFlag ? " AND g.god_mode=1" : "";
        var rows = db.query("""
                SELECT o.id,o.owner,MAX(o.created,o.expires-2592000),o.expires,o.quota,
                       o.contract_charge,o.charge,c.replaces_charge,
                       EXISTS(SELECT 1 FROM recap_adjustments a WHERE a.order_id=o.id AND a.refunded=0),
                       (SELECT username FROM bot_users u WHERE u.bot_user_id=o.owner)
                FROM recap_orders o LEFT JOIN recap_checkouts c ON c.first_charge=o.charge
                WHERE o.charge IS NOT NULL AND o.refunded=0 AND o.expires>? AND o.created<?
                  AND NOT EXISTS(SELECT 1 FROM export_premium g WHERE g.owner=o.owner%s)
                ORDER BY o.owner,o.expires,o.id
                """.formatted(godFilter), (rs, n) -> new Order(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getString(10)),
                request.start(), request.end());
        Map<Long, List<Order>> byOwner = new LinkedHashMap<>();
        for (Order row : rows) byOwner.computeIfAbsent(row.owner(), k -> new ArrayList<>()).add(row);
        List<Award> awards = new ArrayList<>();
        List<Warning> warnings = new ArrayList<>();
        var issued = new java.util.HashSet<>(db.queryForList(
                "SELECT owner FROM recap_compensation_awards WHERE incident_id=?", Long.class, request.incident()));
        for (var entry : byOwner.entrySet()) {
            if (issued.contains(entry.getKey())) {
                warnings.add(new Warning(entry.getKey(), entry.getValue().get(0).username(), "Уже начислено"));
                continue;
            }
            List<Order> orders = entry.getValue();
            if (orders.stream().anyMatch(Order::adjusted)) {
                warnings.add(new Warning(entry.getKey(), orders.get(0).username(), "Неоднозначная старая смена тарифа"));
                continue;
            }
            record Replacement(String previous, long timestamp) { }
            var replacements = db.query("""
                    SELECT c.replaces_charge,o.created FROM recap_checkouts c
                    JOIN recap_orders o ON o.charge=c.first_charge AND o.owner=c.owner
                    WHERE c.owner=? AND c.replaces_charge IS NOT NULL AND o.refunded=0
                    """, (rs, n) -> new Replacement(rs.getString(1), rs.getLong(2)), entry.getKey());
            List<CompensationCalculator.Interval> intervals = new ArrayList<>();
            for (Order order : orders) {
                long end = order.end();
                for (Replacement replacement : replacements) {
                    if (replacement.previous().equals(order.contract())
                            && replacement.timestamp() >= order.start() && replacement.timestamp() < end) {
                        end = replacement.timestamp();
                    }
                }
                if (order.start() < end) intervals.add(new CompensationCalculator.Interval(order.start(), end, order.quota()));
            }
            intervals.sort(Comparator.comparingLong(CompensationCalculator.Interval::start));
            boolean overlap = false;
            long previousEnd = request.start();
            for (var interval : intervals) {
                long left = Math.max(interval.start(), request.start());
                long right = Math.min(interval.end(), request.end());
                if (left >= right) continue;
                if (left < previousEnd) overlap = true;
                previousEnd = Math.max(previousEnd, right);
            }
            if (overlap) {
                warnings.add(new Warning(entry.getKey(), orders.get(0).username(), "Пересекающиеся оплаченные периоды"));
                continue;
            }
            long amount = CompensationCalculator.calculate(request.start(), request.end(), intervals);
            if (amount > 0) awards.add(new Award(entry.getKey(), orders.get(0).username(), amount));
        }
        return new Preview(List.copyOf(awards), List.copyOf(warnings));
    }

    @Transactional
    public Preview issue(Request request, Preview expected, String actor) {
        validate(request);
        if (actor == null || actor.isBlank()) throw new IllegalArgumentException("Actor required");
        Preview result = preview(request);
        if (!result.equals(expected)) throw new IllegalStateException("Preview changed; review it again");
        db.update("INSERT INTO recap_compensation_incidents(id,starts,ends,actor) VALUES(?,?,?,?) ON CONFLICT(id) DO NOTHING",
                request.incident(), request.start(), request.end(), actor);
        Integer matches = db.queryForObject("SELECT COUNT(*) FROM recap_compensation_incidents WHERE id=? AND starts=? AND ends=?",
                Integer.class, request.incident(), request.start(), request.end());
        if (matches == null || matches != 1) throw new IllegalArgumentException("Incident interval changed");
        long now = System.currentTimeMillis() / 1000;
        for (Award award : result.awards()) {
            Integer exists = db.queryForObject("SELECT COUNT(*) FROM recap_compensation_awards WHERE incident_id=? AND owner=?",
                    Integer.class, request.incident(), award.owner());
            if (exists != null && exists != 0) continue;
            String grant = "comp." + UUID.randomUUID();
            db.update("INSERT INTO recap_grants(id,owner,expires,quota,remaining,plan_id,revoked,full_history) VALUES(?,?,?,?,?,'compensation',0,0)",
                    grant, award.owner(), now + PERIOD, award.amount(), award.amount());
            db.update("INSERT INTO recap_compensation_awards(incident_id,owner,grant_id,amount,created) VALUES(?,?,?,?,?)",
                    request.incident(), award.owner(), grant, award.amount(), now);
        }
        return result;
    }
    private static void validate(Request request) {
        if (request == null || request.incident() == null || request.incident().isBlank()
                || request.incident().length() > 100 || request.start() < 0 || request.end() <= request.start()
                || request.end() > System.currentTimeMillis() / 1000) throw new IllegalArgumentException("Invalid incident");
    }
}
