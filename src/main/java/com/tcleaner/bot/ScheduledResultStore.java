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
                         String exportId, String status, String deliveryId, String errorCode) { }

    /** Replaying the same create is safe; a task cannot be rebound to different input. */
    public Result create(long owner, String task, long scheduleId, String revision, long run, String exportId) {
        requireText(task);
        requireText(revision);
        requireText(exportId);
        db.update("""
                INSERT INTO scheduled_results(owner,task,schedule_id,revision,run,export_id,status)
                VALUES(?,?,?,?,?,?,'preparing') ON CONFLICT(owner,task) DO NOTHING
                """, owner, task, scheduleId, revision, run, exportId);
        Result result = find(owner, task).orElseThrow();
        if (result.scheduleId() != scheduleId || result.run() != run
                || !result.revision().equals(revision) || !result.exportId().equals(exportId)) {
            throw new IllegalStateException("Scheduled task already has different input");
        }
        return result;
    }

    public Optional<Result> find(long owner, String task) {
        return db.query("SELECT owner,task,schedule_id,revision,run,export_id,status,delivery_id,error_code FROM scheduled_results WHERE owner=? AND task=?",
                (rs, i) -> new Result(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                        rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)),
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

    private static void requireText(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Value is required");
    }
}
