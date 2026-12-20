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
    public record Award(long owner, long amount) { }
    public record Preview(List<Award> awards, List<String> warnings) { }
    private record Order(String id, long owner, long start, long end, int quota, String contract,
                         String charge, String replaces, boolean adjusted) { }

    public Preview preview(Request request) {
        validate(request);
        var rows = db.query("""
                SELECT o.id,o.owner,MAX(o.created,o.expires-2592000),o.expires,o.quota,
                       o.contract_charge,o.charge,c.replaces_charge,
                       EXISTS(SELECT 1 FROM recap_adjustments a WHERE a.order_id=o.id)
                FROM recap_orders o LEFT JOIN recap_checkouts c ON c.first_charge=o.charge
                WHERE o.charge IS NOT NULL AND o.refunded=0 AND o.expires>? AND o.created<?
                  AND NOT EXISTS(SELECT 1 FROM god_mode g WHERE g.owner=o.owner)
                ORDER BY o.owner,o.expires,o.id
                """, (rs, n) -> new Order(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(9)),
                request.start(), request.end());
        Map<Long, List<Order>> byOwner = new LinkedHashMap<>();
        for (Order row : rows) byOwner.computeIfAbsent(row.owner(), k -> new ArrayList<>()).add(row);
        List<Award> awards = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (var entry : byOwner.entrySet()) {
            List<Order> orders = entry.getValue();
            if (orders.stream().anyMatch(Order::adjusted)) {
                warnings.add("Неоднозначная старая смена тарифа: " + entry.getKey());
                continue;
            }
            List<CompensationCalculator.Interval> intervals = new ArrayList<>();
            for (Order order : orders) {
                long end = order.end();
                for (Order replacement : orders) {
                    if (replacement.replaces() != null && replacement.replaces().equals(order.contract())
                            && replacement.start() >= order.start() && replacement.start() < end) {
                        end = replacement.start();
                    }
                }
                if (order.start() < end) intervals.add(new CompensationCalculator.Interval(order.start(), end, order.quota()));
            }
            intervals.sort(Comparator.comparingLong(CompensationCalculator.Interval::start));
            boolean overlap = false;
            for (int i = 1; i < intervals.size(); i++) {
                if (intervals.get(i).start() < intervals.get(i - 1).end()
                        && intervals.get(i).start() < request.end()
                        && intervals.get(i - 1).end() > request.start()) overlap = true;
            }
            if (overlap) {
                warnings.add("Пересекающиеся оплаченные периоды: " + entry.getKey());
                continue;
            }
            long amount = CompensationCalculator.calculate(request.start(), request.end(), intervals);
            if (amount > 0) awards.add(new Award(entry.getKey(), amount));
        }
        return new Preview(List.copyOf(awards), List.copyOf(warnings));
    }

    @Transactional
    public Preview issue(Request request, String actor) {
        validate(request);
        if (actor == null || actor.isBlank()) throw new IllegalArgumentException("Actor required");
        Preview result = preview(request);
        if (!result.warnings().isEmpty()) throw new IllegalStateException("Ambiguous paid periods require review");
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
