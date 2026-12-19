package com.tcleaner.dashboard.service.stats;

import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.dto.ChatStatsRow;
import com.tcleaner.dashboard.dto.EventRowDto;
import com.tcleaner.dashboard.dto.OverviewDto;
import com.tcleaner.dashboard.dto.TimeSeriesPointDto;
import com.tcleaner.dashboard.dto.UserDetailDto;
import com.tcleaner.dashboard.dto.UserStatsRow;
import com.tcleaner.dashboard.util.PaginationUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.tcleaner.dashboard.config.CacheConfig.HISTORICAL;
import static com.tcleaner.dashboard.config.CacheConfig.LIVE;
import static com.tcleaner.dashboard.config.CacheConfig.PROFILE;

/**
 * Читающая сторона дашборда: агрегации через native SQL (SQLite + strftime-bucket'ы).
 * Все методы read-only. JdbcTemplate шарит spring.datasource с JPA, поэтому
 * @Transactional(readOnly=true) корректно открывает транзакцию через
 * JpaTransactionManager, а JdbcTemplate берёт connection из неё через
 * DataSourceUtils. ВАЖНО: sqlite-jdbc игнорирует Connection.setReadOnly() —
 * флаг служит интенцией для читателя и Hibernate FlushMode hint, но физически
 * write-statement через JdbcTemplate не блокируется. Не добавлять write-методы
 * в этот класс.
 */
@Service
@org.springframework.transaction.annotation.Transactional(readOnly = true)
public class StatsQueryService {

    private final JdbcTemplate jdbc;
    // Self-reference через Spring proxy — без этого nested вызовы (overview → topUsers)
    // игнорируют @Cacheable advice и бьют SQL на каждый запрос. @Lazy ломает цикл бинов.
    private final StatsQueryService self;

    public StatsQueryService(JdbcTemplate jdbc, @Lazy @Autowired StatsQueryService self) {
        this.jdbc = jdbc;
        this.self = self;
    }

    // Единая точка фильтрации: склеивает SQL-фрагмент bot_user_id и добавляет параметр,
    // устраняя if/else-дубликаты во всех топ-методах.
    private static boolean byUser(Long botUserId) {
        return botUserId != null && botUserId > 0;
    }

    @Cacheable(value = LIVE, key = "'overview:' + #period.toString() + ':' + #botUserId")
    public OverviewDto overview(StatsPeriod period, Long botUserId) {
        long[] totals = periodTotals(period, botUserId);
        long users = activeUsers(period, botUserId);

        return new OverviewDto(
                totals[0], totals[1], totals[2],
                users,
                self.topUsersByPeriod(period, 10, botUserId),
                self.topChats(period, botUserId, 10),
                self.statusBreakdown(period, botUserId),
                null, null, null, null);
    }

    /**
     * Три агрегата (exports, messages, bytes) за период — без top/breakdown.
     */
    private long[] periodTotals(StatsPeriod period, Long botUserId) {
        String from = period.fromSql();
        String to = period.toSql();
        String sql = "SELECT COUNT(*) AS exports, "
                + "COALESCE(SUM(messages_count), 0) AS messages, "
                + "COALESCE(SUM(bytes_count), 0) AS bytes "
                + "FROM export_events WHERE started_at >= ? AND started_at <= ?"
                + (byUser(botUserId) ? " AND bot_user_id = ?" : "");
        Object[] args = byUser(botUserId)
                ? new Object[]{from, to, botUserId}
                : new Object[]{from, to};
        Long[] result = jdbc.queryForObject(sql,
                (rs, n) -> new Long[]{
                        rs.getLong("exports"),
                        rs.getLong("messages"),
                        rs.getLong("bytes")},
                args);
        return result != null
                ? new long[]{result[0], result[1], result[2]}
                : new long[]{0, 0, 0};
    }

    /**
     * Overview + дельта vs предыдущий период той же длины.
     * Delta = ((current - prev) / prev) * 100. prev==0 → null.
     */
    @Cacheable(value = LIVE, key = "'overviewWithDelta:' + #period.toString() + ':' + #botUserId")
    public OverviewDto overviewWithDelta(StatsPeriod period, Long botUserId) {
        long[] current = periodTotals(period, botUserId);
        long[] prev = periodTotals(period.previous(), botUserId);
        long users = activeUsers(period, botUserId);
        long usersPrev = activeUsers(period.previous(), botUserId);
        return new OverviewDto(
                current[0], current[1], current[2],
                users,
                self.topUsersByPeriod(period, 10, botUserId),
                self.topChats(period, botUserId, 10),
                self.statusBreakdown(period, botUserId),
                computeDeltaPercent(current[0], prev[0]),
                computeDeltaPercent(current[1], prev[1]),
                computeDeltaPercent(current[2], prev[2]),
                computeDeltaPercent(users, usersPrev));
    }

    private static Double computeDeltaPercent(long current, long previous) {
        if (previous == 0) {
            return null;
        }
        return ((double) (current - previous) / previous) * 100.0;
    }

    @Cacheable(value = HISTORICAL, key = "'topUsers:' + #limit + ':' + #botUserId")
    public List<UserStatsRow> topUsers(int limit, Long botUserId) {
        String base = "SELECT bot_user_id, username, display_name, total_exports, "
                + "total_messages, total_bytes, last_seen FROM bot_users ";
        if (byUser(botUserId)) {
            return jdbc.query(base + "WHERE bot_user_id = ? LIMIT ?",
                    userStatsMapper(), botUserId, limit);
        }
        return jdbc.query(base + "ORDER BY total_exports DESC LIMIT ?",
                userStatsMapper(), limit);
    }

    @Cacheable(value = HISTORICAL, key = "'topUsersByPeriod:' + #period.toString() + ':' + #limit + ':' + #botUserId")
    public List<UserStatsRow> topUsersByPeriod(StatsPeriod period, int limit, Long botUserId) {
        // Atomicity: оба jdbc.query() работают в одной транзакции (классовый @Transactional)
        // → один connection через DataSourceUtils → один WAL snapshot SQLite. Без транзакции
        // bot_users мог бы быть удалён между шагами → null username.
        String from = period.fromSql();
        String to = period.toSql();
        // Step 1: aggregate-only query — no JOIN, fully covered by idx_events_overview_covering
        String aggSql = "SELECT e.bot_user_id, "
                + "COUNT(*) AS total_exports, "
                + "COALESCE(SUM(e.messages_count), 0) AS total_messages, "
                + "COALESCE(SUM(e.bytes_count), 0) AS total_bytes, "
                + "MAX(e.started_at) AS last_seen "
                + "FROM export_events e "
                + "WHERE e.started_at >= ? AND e.started_at <= ? "
                + (byUser(botUserId) ? "AND e.bot_user_id = ? " : "")
                + "GROUP BY e.bot_user_id ORDER BY total_exports DESC LIMIT ?";
        Object[] aggArgs = byUser(botUserId)
                ? new Object[]{from, to, botUserId, PaginationUtils.clamp(limit, 500)}
                : new Object[]{from, to, PaginationUtils.clamp(limit, 500)};

        record AggRow(long userId, int exports, long messages, long bytes, String lastSeen) {}
        List<AggRow> agg = jdbc.query(aggSql,
                (rs, n) -> new AggRow(rs.getLong("bot_user_id"), rs.getInt("total_exports"),
                        rs.getLong("total_messages"), rs.getLong("total_bytes"),
                        toIso(rs.getString("last_seen"))),
                aggArgs);
        if (agg.isEmpty()) return List.of();

        // Step 2: batch lookup usernames by PK — O(1) per user vs JOIN on every event row
        String placeholders = "?,".repeat(agg.size());
        placeholders = placeholders.substring(0, placeholders.length() - 1);
        Map<Long, String[]> userMeta = new java.util.HashMap<>();
        jdbc.query("SELECT bot_user_id, username, display_name FROM bot_users WHERE bot_user_id IN (" + placeholders + ")",
                (rs, n) -> {
                    userMeta.put(rs.getLong("bot_user_id"),
                            new String[]{rs.getString("username"), rs.getString("display_name")});
                    return null;
                },
                agg.stream().map(AggRow::userId).toArray());

        return agg.stream().map(r -> {
            String[] meta = userMeta.getOrDefault(r.userId(), new String[]{null, null});
            return new UserStatsRow(r.userId(), meta[0], meta[1], r.exports(), r.messages(), r.bytes(), r.lastSeen());
        }).toList();
    }

    private static org.springframework.jdbc.core.RowMapper<UserStatsRow> userStatsMapper() {
        return (rs, n) -> new UserStatsRow(
                rs.getLong("bot_user_id"), rs.getString("username"),
                rs.getString("display_name"), rs.getInt("total_exports"),
                rs.getLong("total_messages"), rs.getLong("total_bytes"),
                toIso(rs.getString("last_seen")));
    }

    @Cacheable(value = HISTORICAL, key = "'topChats:' + #period.toString() + ':' + #botUserId + ':' + #limit")
    public List<ChatStatsRow> topChats(StatsPeriod period, Long botUserId, int limit) {
        // Atomicity: см. topUsersByPeriod — split на 2 query безопасен внутри @Transactional.
        String from = period.fromSql();
        String to = period.toSql();
        // Step 1: aggregate-only — covered by idx_events_topchats_covering, no JOIN
        String aggSql = "SELECT e.chat_ref_id, "
                + "COUNT(*) AS export_count, "
                + "COALESCE(SUM(e.messages_count), 0) AS total_messages, "
                + "COALESCE(SUM(e.bytes_count), 0) AS total_bytes "
                + "FROM export_events e "
                + "WHERE e.started_at >= ? AND e.started_at <= ? "
                + (byUser(botUserId) ? "AND e.bot_user_id = ? " : "")
                + "GROUP BY e.chat_ref_id ORDER BY total_bytes DESC LIMIT ?";
        Object[] aggArgs = byUser(botUserId)
                ? new Object[]{from, to, botUserId, limit}
                : new Object[]{from, to, limit};

        record AggRow(long chatRefId, long exports, long messages, long bytes) {}
        List<AggRow> agg = jdbc.query(aggSql,
                (rs, n) -> new AggRow(rs.getLong("chat_ref_id"), rs.getLong("export_count"),
                        rs.getLong("total_messages"), rs.getLong("total_bytes")),
                aggArgs);
        if (agg.isEmpty()) return List.of();

        // Step 2: batch lookup chat meta by PK
        String placeholders = "?,".repeat(agg.size());
        placeholders = placeholders.substring(0, placeholders.length() - 1);
        record ChatMeta(String canonicalId, String title, Integer topicId) {}
        Map<Long, ChatMeta> chatMeta = new java.util.HashMap<>();
        jdbc.query("SELECT id, canonical_chat_id, chat_title, topic_id FROM chats WHERE id IN (" + placeholders + ")",
                (rs, n) -> {
                    chatMeta.put(rs.getLong("id"),
                            new ChatMeta(rs.getString("canonical_chat_id"), rs.getString("chat_title"),
                                    (Integer) rs.getObject("topic_id")));
                    return null;
                },
                agg.stream().map(AggRow::chatRefId).toArray());

        return agg.stream().map(r -> {
            ChatMeta meta = chatMeta.getOrDefault(r.chatRefId(), new ChatMeta(null, null, null));
            return new ChatStatsRow(r.chatRefId(), meta.canonicalId(), meta.title(), meta.topicId(),
                    r.exports(), r.messages(), r.bytes());
        }).toList();
    }

    @Cacheable(value = HISTORICAL, key = "'statusBreakdown:' + #period.toString() + ':' + #botUserId")
    public Map<String, Long> statusBreakdown(StatsPeriod period, Long botUserId) {
        String from = period.fromSql();
        String to = period.toSql();
        String sql = "SELECT status, COUNT(*) AS cnt FROM export_events "
                + "WHERE started_at >= ? AND started_at <= ? "
                + (byUser(botUserId) ? "AND bot_user_id = ? " : "")
                + "GROUP BY status";
        Object[] args = byUser(botUserId)
                ? new Object[]{from, to, botUserId}
                : new Object[]{from, to};
        List<StatusBreakdownRow> rows = jdbc.query(sql,
                (rs, n) -> new StatusBreakdownRow(rs.getString("status"), rs.getLong("cnt")),
                args);
        Map<String, Long> result = new LinkedHashMap<>();
        for (StatusBreakdownRow row : rows) {
            result.put(row.status(), row.count());
        }
        return result;
    }

    private record StatusBreakdownRow(String status, long count) {}

    @Cacheable(value = HISTORICAL, key = "'timeSeries:' + #period.toString() + ':' + (#metric == null ? 'exports' : #metric) + ':' + #botUserId")
    public List<TimeSeriesPointDto> timeSeries(StatsPeriod period, String metric, Long botUserId) {
        String fmt = period.strftimeFormat();
        String from = period.fromSql();
        String to = period.toSql();
        // aggregate и fmt — whitelist через switch/enum, не пользовательский ввод.
        String aggregate = switch (metric == null ? "exports" : metric) {
            case "messages" -> "COALESCE(SUM(messages_count), 0)";
            case "bytes" -> "COALESCE(SUM(bytes_count), 0)";
            case "users" -> "COUNT(DISTINCT bot_user_id)";
            default -> "COUNT(*)";
        };
        String groupBucket = "strftime('" + fmt + "', started_at)";
        String sql = "SELECT " + groupBucket + " AS period, " + aggregate + " AS value "
                + "FROM export_events WHERE started_at >= ? AND started_at <= ? "
                + (byUser(botUserId) ? "AND bot_user_id = ? " : "")
                + "GROUP BY period ORDER BY period";
        Object[] args = byUser(botUserId)
                ? new Object[]{from, to, botUserId}
                : new Object[]{from, to};
        List<TimeSeriesPointDto> raw = jdbc.query(sql,
                (rs, n) -> new TimeSeriesPointDto(rs.getString("period"), rs.getLong("value")),
                args);

        Map<String, Long> filled = new LinkedHashMap<>();
        period.allPeriodKeys().forEach(k -> filled.put(k, 0L));
        raw.forEach(p -> filled.put(p.period(), p.value()));
        return filled.entrySet().stream()
                .map(e -> new TimeSeriesPointDto(e.getKey(), e.getValue()))
                .toList();
    }

    /**
     * Последние N событий с опциональными фильтрами. Чувствительно к RBAC —
     * контроллер обязан передать эффективный botUserId (0 = «все», только ADMIN).
     */
    @Cacheable(value = LIVE, key = "'recentEvents:' + #botUserId + ':' + #chatRefId + ':' + #status + ':' + #limit")
    public List<EventRowDto> recentEvents(Long botUserId, Long chatRefId,
                                          String status, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT e.task_id, e.bot_user_id, u.username, u.display_name, "
                + "c.chat_title, c.canonical_chat_id, c.topic_id, "
                + "e.started_at, e.finished_at, e.status, "
                + "e.messages_count, e.bytes_count, e.source, "
                + "CASE WHEN e.status='FAILED' THEN 'Export failed' ELSE NULL END AS error_message "
                + "FROM export_events e "
                + "LEFT JOIN bot_users u ON e.bot_user_id = u.bot_user_id "
                + "LEFT JOIN chats c ON e.chat_ref_id = c.id "
                + "WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (byUser(botUserId)) {
            sql.append("AND e.bot_user_id = ? ");
            args.add(botUserId);
        }
        if (chatRefId != null && chatRefId > 0) {
            sql.append("AND e.chat_ref_id = ? ");
            args.add(chatRefId);
        }
        if (status != null && !status.isBlank()) {
            try {
                ExportStatus normalized = ExportStatus.valueOf(status.trim().toUpperCase(java.util.Locale.ROOT));
                sql.append("AND e.status = ? ");
                args.add(normalized.name());
            } catch (IllegalArgumentException ex) {
                return java.util.List.of();
            }
        }
        sql.append("ORDER BY e.started_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 500)));

        return jdbc.query(sql.toString(),
                (rs, n) -> new EventRowDto(
                        rs.getString("task_id"), rs.getLong("bot_user_id"),
                        rs.getString("username"), rs.getString("display_name"),
                        rs.getString("chat_title"),
                        rs.getString("canonical_chat_id"), (Integer) rs.getObject("topic_id"),
                        toIso(rs.getString("started_at")), toIso(rs.getString("finished_at")),
                        rs.getString("status"),
                        nullableLong(rs.getObject("messages_count")),
                        nullableLong(rs.getObject("bytes_count")),
                        rs.getString("source"), rs.getString("error_message")),
                args.toArray());
    }

    private long activeUsers(StatsPeriod period, Long botUserId) {
        String sql = "SELECT COUNT(DISTINCT bot_user_id) FROM export_events "
                + "WHERE started_at >= ? AND started_at <= ?"
                + (byUser(botUserId) ? " AND bot_user_id = ?" : "");
        Object[] args = byUser(botUserId)
                ? new Object[]{period.fromSql(), period.toSql(), botUserId}
                : new Object[]{period.fromSql(), period.toSql()};
        Long result = jdbc.queryForObject(sql, Long.class, args);
        return result != null ? result : 0L;
    }

    private static Long nullableLong(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        return null;
    }

    /** SQLite "YYYY-MM-DD HH:MM:SS.sss" → ISO-8601 "YYYY-MM-DDTHH:MM:SS.sssZ" для JS Date. */
    private static String toIso(String sqlite) {
        if (sqlite == null) return null;
        return sqlite.replace(' ', 'T') + "Z";
    }

    @Cacheable(value = PROFILE, key = "'userDetail:' + #botUserId")
    public UserDetailDto userDetail(long botUserId) {
        return jdbc.queryForObject(
                "SELECT bot_user_id, username, display_name, total_exports, "
                + "total_messages, total_bytes, first_seen, last_seen "
                + "FROM bot_users WHERE bot_user_id = ?",
                (rs, n) -> new UserDetailDto(
                        rs.getLong("bot_user_id"), rs.getString("username"),
                        rs.getString("display_name"), rs.getInt("total_exports"),
                        rs.getLong("total_messages"), rs.getLong("total_bytes"),
                        toIso(rs.getString("first_seen")), toIso(rs.getString("last_seen"))),
                botUserId);
    }
}
