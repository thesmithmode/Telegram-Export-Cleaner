package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Announcements {
    public record Preview(String id, String text, int total) {}
    public record Report(String id, String text, long started, boolean cancelled, int total,
                         int queued, int sent, int rejected, int unknown, long pauseUntil) {}
    private record Target(String id, long owner, String body, int attempts) {}
    private final JdbcTemplate db;
    private final ObjectProvider<BotMessenger> bots;
    private final long admin;
    private final AtomicBoolean hasActiveAnnouncement = new AtomicBoolean();
    private final Object dispatchStateLock = new Object();

    Announcements(JdbcTemplate db, ObjectProvider<BotMessenger> bots,
                  @Value("${dashboard.auth.admin.telegram-id:0}") long admin) {
        this.db = db;
        this.bots = bots;
        this.admin = admin;
    }

    @Transactional
    public Preview preview(String text) {
        if (text == null || text.isBlank() || text.length() > 4096 || AiProviders.recognizableKey(text))
            throw new IllegalArgumentException("Проверьте текст объявления");
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO announcements(id,body) VALUES(?,?)", id, text);
        int count = db.update("""
                INSERT INTO announcement_targets(announcement,owner)
                SELECT ?,bot_user_id FROM bot_users WHERE bot_user_id>0 AND bot_user_id<>?
                """, id, admin);
        return new Preview(id, text, count);
    }

    @EventListener(ApplicationReadyEvent.class)
    void initializeDispatchState() {
        synchronized (dispatchStateLock) {
            hasActiveAnnouncement.set(hasQueuedTargets());
        }
    }

    public void start(UUID id) {
        if (bots.getIfAvailable() == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        synchronized (dispatchStateLock) {
            int started = db.update("""
                    UPDATE announcements SET started=unixepoch()
                    WHERE id=? AND started IS NULL AND cancelled IS NULL AND created>unixepoch()-600
                    AND EXISTS(SELECT 1 FROM announcement_targets WHERE announcement=announcements.id)
                    AND NOT EXISTS(SELECT 1 FROM announcements a WHERE a.started IS NOT NULL AND a.cancelled IS NULL
                        AND EXISTS(SELECT 1 FROM announcement_targets t WHERE t.announcement=a.id AND t.status='QUEUED'))
                    """, id.toString());
            if (started != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
            hasActiveAnnouncement.set(true);
        }
    }

    public void cancel(UUID id) {
        db.update("UPDATE announcements SET cancelled=unixepoch() WHERE id=? AND cancelled IS NULL", id.toString());
    }

    public List<Report> history() {
        return db.query("""
                WITH recent AS (SELECT * FROM announcements WHERE started IS NOT NULL
                    ORDER BY started DESC,rowid DESC LIMIT 20)
                SELECT a.id,a.body,a.started,a.cancelled IS NOT NULL,count(*),sum(t.status='QUEUED'),
                       sum(t.status='SENT'),sum(t.status='REJECTED'),sum(t.status='UNKNOWN'),a.pause_until
                FROM recent a JOIN announcement_targets t ON a.id=t.announcement
                GROUP BY a.id ORDER BY a.started DESC
                """, (r,i) -> new Report(r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4),
                r.getInt(5),r.getInt(6),r.getInt(7),r.getInt(8),r.getInt(9),r.getLong(10)));
    }

    @Scheduled(fixedDelay = 60000)
    void purge() {
        db.update("DELETE FROM announcements WHERE started IS NULL AND (cancelled IS NOT NULL OR created<=unixepoch()-600)");
    }

    // One recipient at a time. A crash after claiming leaves UNKNOWN and never replays a send.
    @Scheduled(fixedDelay = 300)
    void dispatch() {
        if (!hasActiveAnnouncement.get()) return;
        BotMessenger bot = bots.getIfAvailable();
        if (bot == null) return;
        Target target = db.query("""
                SELECT a.id,t.owner,a.body,t.attempts FROM announcements a
                JOIN announcement_targets t ON t.announcement=a.id
                  AND t.owner=(SELECT owner FROM announcement_targets WHERE announcement=a.id AND status='QUEUED'
                               ORDER BY owner LIMIT 1)
                WHERE a.started IS NOT NULL AND a.cancelled IS NULL
                  AND NOT EXISTS(SELECT 1 FROM announcements WHERE pause_until>unixepoch())
                LIMIT 1
                """, r -> r.next() ? new Target(r.getString(1),r.getLong(2),r.getString(3),r.getInt(4)) : null);
        if (target == null) {
            synchronized (dispatchStateLock) {
                hasActiveAnnouncement.set(hasQueuedTargets());
            }
            return;
        }
        if (db.update("""
                UPDATE announcement_targets SET status='UNKNOWN',attempts=attempts+1
                WHERE announcement=? AND owner=? AND status='QUEUED'
                  AND EXISTS(SELECT 1 FROM announcements WHERE id=? AND cancelled IS NULL)
                """,target.id(),target.owner(),target.id()) != 1) return;
        var outcome = bot.announce(target.owner(),target.body());
        String status = outcome.status();
        if (outcome.retryAfter() > 0) {
            db.update("UPDATE announcements SET pause_until=unixepoch()+? WHERE id=?",outcome.retryAfter()+1L,target.id());
            if (target.attempts() >= 2) status = "REJECTED";
        }
        db.update("UPDATE announcement_targets SET status=? WHERE announcement=? AND owner=?",
                status,target.id(),target.owner());
    }

    private boolean hasQueuedTargets() {
        Boolean queued = db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM announcements a JOIN announcement_targets t ON t.announcement=a.id
                    WHERE a.started IS NOT NULL AND a.cancelled IS NULL AND t.status='QUEUED')
                """, Boolean.class);
        return Boolean.TRUE.equals(queued);
    }
}
