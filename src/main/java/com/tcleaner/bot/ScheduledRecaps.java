package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** An absent row means file only. A null instruction selects the localized brief prompt. */
@Service
public class ScheduledRecaps {
    private final JdbcTemplate db;
    private final AiVault vault;
    private final SubscriptionService subscriptions;
    private final ExportJobProducer producer;

    public ScheduledRecaps(JdbcTemplate db, AiVault vault, SubscriptionService subscriptions, ExportJobProducer producer) {
        this.db = db;
        this.vault = vault;
        this.subscriptions = subscriptions;
        this.producer = producer;
    }

    record Dispatch(String revision, long run) {}

    record Settings(String revision, String keyId, boolean custom, Instant run) {
        Settings(String revision, String keyId, boolean custom) {
            this(revision, keyId, custom, null);
        }
    }

    Optional<Settings> settings(long owner, long id) {
        return db.query("SELECT revision,key_id,instruction IS NOT NULL FROM ai_schedules WHERE owner=? AND id=?",
                (rs, i) -> new Settings(rs.getString(1), rs.getString(2), rs.getBoolean(3)), owner, id)
                .stream().findFirst();
    }

    @Transactional
    public ChatSubscription create(long owner, long chat, int period, String time, boolean links, Long paused,
                                   String keyId, String instruction) {
        var row = subscriptions.createReviewed(owner, chat, period, time, links, paused);
        return save(owner, row.getId(), null, keyId, instruction);
    }

    @Transactional
    public ChatSubscription save(long owner, long id, String expected, String keyId, String instruction) {
        var row = subscriptions.findOwned(owner, id).filter(s -> s.getStatus() != SubscriptionStatus.ARCHIVED)
                .orElseThrow();
        if (!vault.enabled() || instruction != null && (instruction.isBlank() || instruction.length() > 2000
                || AiProviders.recognizableKey(instruction)) || keyId != null && vault.namedProfile(owner, keyId)
                .filter(p -> AiProviders.supportsRecap(p.credential().provider())).isEmpty()) {
            throw new AiVault.Unavailable();
        }
        byte[] cipher = null;
        if (instruction != null) {
            byte[] plain = instruction.getBytes(StandardCharsets.UTF_8);
            try {
                cipher = vault.seal(plain, "schedule:" + owner + ":" + id);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
        String revision = UUID.randomUUID().toString();
        int changed = expected == null ? db.update("""
                INSERT INTO ai_schedules(id,owner,instruction,key_id,revision,enabled_at)
                VALUES(?,?,?,?,?,unixepoch()) ON CONFLICT(id) DO NOTHING
                """, id, owner, cipher, keyId, revision) : db.update("""
                UPDATE ai_schedules SET instruction=?,key_id=?,revision=?,enabled_at=unixepoch()
                WHERE id=? AND owner=? AND revision=?
                """, cipher, keyId, revision, id, owner, expected);
        if (changed != 1) throw new IllegalStateException("Schedule changed");
        return row;
    }

    void disable(long owner, long id, String revision) {
        if (db.update("DELETE FROM ai_schedules WHERE owner=? AND id=? AND revision=?", owner, id, revision) != 1) {
            throw new IllegalStateException("Schedule changed");
        }
    }

    private Optional<ChatSubscription> currentRun(long owner, long id) {
        return subscriptions.findOwned(owner, id).filter(s -> s.getStatus() == SubscriptionStatus.ACTIVE
                && !s.isDispatchRevoked() && s.getLastRunAt() != null);
    }

    boolean validTask(long owner, long id, String task) {
        var row = currentRun(owner, id).orElse(null);
        if (row == null) return false;
        String end = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(row.getLastRunAt().atOffset(ZoneOffset.UTC));
        return producer.subscriptionTaskId(owner, id, end).equals(task);
    }

    // Called after validTask. A late opt-in or edit leaves this dispatch file-only.
    boolean fileOnly(long owner, long id, String task) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM chat_subscriptions s
                  LEFT JOIN ai_schedules a ON a.id=s.id AND a.owner=s.bot_user_id
                  WHERE s.bot_user_id=? AND s.id=? AND s.status='ACTIVE' AND s.dispatch_revoked=0
                    AND (a.id IS NULL OR (a.enabled_at>=unixepoch(s.last_run_at)
                         AND (a.last_task IS NULL OR a.last_task<>?))))
                """, Boolean.class, owner, id, task);
    }

    // Only the most recent, still active dispatch can start a recap. Never apply new
    // consent retroactively to a file that was already queued before configuration.
    Optional<Settings> claim(long owner, long id, String task) {
        var row = currentRun(owner, id).orElse(null);
        if (row == null) return Optional.empty();
        var run = row.getLastRunAt();
        String end = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(run.atOffset(ZoneOffset.UTC));
        if (!producer.subscriptionTaskId(owner, id, end).equals(task)) return Optional.empty();
        // Hibernate stores UTC text. Match the dispatch second independently of the JDBC time zone.
        return db.query("""
                UPDATE ai_schedules SET last_task=? WHERE owner=? AND id=? AND enabled_at<?
                  AND (last_task IS NULL OR last_task<>?)
                  AND EXISTS(SELECT 1 FROM chat_subscriptions WHERE id=? AND bot_user_id=? AND status='ACTIVE' AND dispatch_revoked=0
                             AND unixepoch(last_run_at)=?)
                RETURNING revision,key_id,instruction IS NOT NULL
                """, (rs, i) -> new Settings(rs.getString(1), rs.getString(2), rs.getBoolean(3), run),
                task, owner, id, run.getEpochSecond(), task, id, owner, run.getEpochSecond()).stream().findFirst();
    }

    boolean current(long owner, Dispatch dispatch) {
        return db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_schedules a JOIN chat_subscriptions s ON s.id=a.id
                  WHERE a.owner=? AND a.revision=? AND s.bot_user_id=a.owner AND s.status='ACTIVE' AND s.dispatch_revoked=0
                    AND unixepoch(s.last_run_at)=?)
                """, Boolean.class, owner, dispatch.revision(), dispatch.run());
    }

    String instruction(long owner, long id, Settings settings, String brief) {
        // A newer export may have started while Telegram was serving the document.
        if (settings.run() == null) throw new AiVault.Unavailable();
        var sealed = db.query("""
                SELECT a.instruction FROM ai_schedules a JOIN chat_subscriptions s ON s.id=a.id
                WHERE a.owner=? AND a.id=? AND a.revision=? AND s.bot_user_id=a.owner AND s.status='ACTIVE' AND s.dispatch_revoked=0
                  AND unixepoch(s.last_run_at)=?
                """, (rs, i) -> rs.getBytes(1), owner, id, settings.revision(), settings.run().getEpochSecond());
        if (sealed.isEmpty()) throw new AiVault.Unavailable();
        if (!settings.custom()) return brief;
        byte[] bytes = vault.open(sealed.getFirst(), "schedule:" + owner + ":" + id);
        try {
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }
}
