package com.tcleaner.bot;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.Optional;

/** Durable, owner-scoped state for a single scheduled export task. */
@Service
public class ScheduledResultStore {
    private final JdbcTemplate db;

    public ScheduledResultStore(JdbcTemplate db) {
        this.db = db;
    }

    public record Result(long owner, String task, long scheduleId, String revision, long run,
                         String exportId, String status, String deliveryId, String errorCode, String retryId) { }

    /** Replaying the same create is safe; a task cannot be rebound to different input. */
    public Result create(long owner, String task, long scheduleId, String revision, long run, String exportId) {
        requireText(task);
        requireText(revision);
        requireText(exportId);
        db.update("""
                INSERT INTO scheduled_results(owner,task,schedule_id,revision,run,export_id,status,created_at,offered)
                VALUES(?,?,?,?,?,?,'preparing',unixepoch(),0) ON CONFLICT(owner,task) DO NOTHING
                """, owner, task, scheduleId, revision, run, exportId);
        Result result = find(owner, task).orElseThrow();
        if (result.scheduleId() != scheduleId || result.run() != run
                || !result.revision().equals(revision) || !result.exportId().equals(exportId)) {
            throw new IllegalStateException("Scheduled task already has different input");
        }
        return result;
    }

    public Optional<Result> find(long owner, String task) {
        return db.query("SELECT owner,task,schedule_id,revision,run,export_id,status,delivery_id,error_code,retry_id FROM scheduled_results WHERE owner=? AND task=?",
                (rs, i) -> new Result(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                        rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10)),
                owner, task).stream().findFirst();
    }

    public boolean ready(long owner, String task, String deliveryId) {
        requireText(deliveryId);
        int changed = db.update("UPDATE scheduled_results SET status='ready',delivery_id=? WHERE owner=? AND task=? AND status='preparing'", deliveryId, owner, task);
        return changed == 1 || find(owner, task).filter(r -> (r.status().equals("ready") || r.status().equals("delivered"))
                && Objects.equals(r.deliveryId(), deliveryId)).isPresent();
    }

    public boolean failed(long owner, String task, String errorCode) {
        requireText(errorCode);
        int changed = db.update("UPDATE scheduled_results SET status='failed',error_code=? WHERE owner=? AND task=? AND status='preparing'", errorCode, owner, task);
        return changed == 1 || find(owner, task).filter(r -> r.status().equals("failed") && Objects.equals(r.errorCode(), errorCode)).isPresent();
    }

    public boolean delivered(long owner, String task, String deliveryId) {
        requireText(deliveryId);
        int changed = db.update("UPDATE scheduled_results SET status='delivered' WHERE owner=? AND task=? AND status='ready' AND delivery_id=?", owner, task, deliveryId);
        return changed == 1 || find(owner, task).filter(r -> r.status().equals("delivered") && Objects.equals(r.deliveryId(), deliveryId)).isPresent();
    }

    public boolean offered(long owner, String task, String deliveryId) {
        return db.update("UPDATE scheduled_results SET offered=1 WHERE owner=? AND task=? AND status='ready' AND delivery_id=?", owner, task, deliveryId) == 1;
    }

    public boolean ownsPendingDelivery(long owner, String exportId, String deliveryId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM scheduled_results WHERE owner=? AND export_id=?
                  AND (status='preparing' OR (status='ready' AND delivery_id=?)))
                """, Boolean.class, owner, exportId, deliveryId));
    }

    public boolean contains(long owner, String exportId) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM scheduled_results WHERE owner=? AND export_id=?)", Boolean.class, owner, exportId));
    }

    public boolean readyByExport(long owner, String exportId, String deliveryId) {
        return db.query("SELECT task FROM scheduled_results WHERE owner=? AND export_id=?", (rs, i) -> rs.getString(1), owner, exportId)
                .stream().findFirst().map(task -> ready(owner, task, deliveryId)).orElse(false);
    }

    public boolean failedByExport(long owner, String exportId, String errorCode) {
        return db.query("SELECT task FROM scheduled_results WHERE owner=? AND export_id=?", (rs, i) -> rs.getString(1), owner, exportId)
                .stream().findFirst().map(task -> failed(owner, task, errorCode)).orElse(false);
    }

    public boolean retryByExport(long owner, String exportId, String recoveryId) {
        requireText(recoveryId);
        return db.update("UPDATE scheduled_results SET retry_id=? WHERE owner=? AND export_id=? AND status='preparing'", recoveryId, owner, exportId) == 1;
    }

    record Terminal(long scheduleId, String status, boolean recapUnavailable) {
        Terminal(long scheduleId, String status) { this(scheduleId, status, false); }
    }

    public Optional<Terminal> terminal(long owner, String task) {
        return db.query("SELECT schedule_id,status,recap_unavailable FROM scheduled_terminal WHERE owner=? AND task=?", (rs, i) -> new Terminal(rs.getLong(1), rs.getString(2), rs.getBoolean(3)), owner, task).stream().findFirst();
    }

    public void terminal(long owner, long scheduleId, String task, String status) {
        terminal(owner, scheduleId, task, status, false);
    }

    void terminal(long owner, long scheduleId, String task, String status, boolean recapUnavailable) {
        db.update("""
                INSERT INTO scheduled_terminal(owner,task,schedule_id,status,recap_unavailable)
                VALUES(?,?,?,?,?) ON CONFLICT(owner,task) DO NOTHING
                """, owner, task, scheduleId, status, recapUnavailable);
    }

    public boolean expireOrphan(long owner, String task) {
        return db.update("""
                UPDATE scheduled_results SET status='failed', error_code='orphan'
                WHERE owner=? AND task=? AND status='preparing' AND created_at<=unixepoch()-360
                  AND NOT EXISTS(SELECT 1 FROM recap_jobs WHERE owner=scheduled_results.owner AND export_id=scheduled_results.export_id)
                  AND NOT EXISTS(SELECT 1 FROM ai_recap_recovery WHERE owner=scheduled_results.owner AND export_id=scheduled_results.export_id AND unsent IS NOT NULL AND expires_at>unixepoch())
                """, owner, task) == 1;
    }

    // Called in a transaction after the worker has checked its durable ACK and part journals.
    // A paused schedule may resume the same dispatch. Require a later run, archive or deletion.
    boolean retire(long owner, String task, long scheduleId, long completedAt) {
        if (owner <= 0 || scheduleId <= 0 || task == null || task.isBlank()) return false;
        boolean safe = db.queryForObject("""
                SELECT ? > 0 AND ? <= unixepoch()-30*86400
                  AND (NOT EXISTS (SELECT 1 FROM chat_subscriptions WHERE id=?)
                    OR EXISTS (SELECT 1 FROM chat_subscriptions
                    WHERE id=? AND bot_user_id=? AND (status='ARCHIVED' OR unixepoch(last_run_at)>?)))
                  AND NOT EXISTS (SELECT 1 FROM scheduled_terminal
                    WHERE owner=? AND task=? AND schedule_id<>?)
                  AND NOT EXISTS (SELECT 1 FROM scheduled_results r WHERE r.owner=? AND r.task=? AND (
                    r.schedule_id<>? OR r.status NOT IN ('delivered','failed') OR r.run>?
                    OR r.created_at IS NULL OR r.created_at>unixepoch()-30*86400
                    OR EXISTS (SELECT 1 FROM recap_jobs WHERE owner=r.owner AND export_id=r.export_id)
                    OR EXISTS (SELECT 1 FROM ai_recap_recovery WHERE owner=r.owner AND export_id=r.export_id
                               AND (unsent IS NOT NULL OR expires_at>unixepoch()))))
                """, Boolean.class, completedAt, completedAt, scheduleId, scheduleId, owner, completedAt,
                owner, task, scheduleId, owner, task, scheduleId, completedAt);
        if (!safe) return false;
        db.update("DELETE FROM scheduled_results WHERE owner=? AND task=? AND schedule_id=?", owner, task, scheduleId);
        db.update("DELETE FROM scheduled_terminal WHERE owner=? AND task=? AND schedule_id=?", owner, task, scheduleId);
        // Missing rows are valid for file-only deliveries and retries after a lost response.
        return true;
    }

    private static void requireText(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Value is required");
    }
}
