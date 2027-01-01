package com.tcleaner.bot;

import com.tcleaner.ai.AiVault;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

@Service
public class ScheduledRecapService {
    private final ScheduledResultStore store;
    private final ScheduledRecaps schedules;
    private final AiVault vault;

    ScheduledRecapService(ScheduledResultStore store, ScheduledRecaps schedules, AiVault vault) {
        this.store = store; this.schedules = schedules; this.vault = vault;
    }

    record Prepared(String status, String exportId, int size, ScheduledRecaps.Settings settings, boolean recapUnavailable) {
        Prepared(String status, String exportId, int size, ScheduledRecaps.Settings settings) {
            this(status, exportId, size, settings, false);
        }
    }

    @Transactional
    public Prepared prepare(long owner, long subscription, String task, String text, boolean tooLarge) {
        return resolve(owner, subscription, task, text, tooLarge, false);
    }

    @Transactional
    public Prepared fileOnly(long owner, long subscription, String task) {
        return resolve(owner, subscription, task, null, false, true);
    }

    private Prepared resolve(long owner, long subscription, String task, String text, boolean tooLarge, boolean fallback) {
        var existing = store.find(owner, task);
        if (existing.isPresent()) {
            var row = existing.get();
            if (row.scheduleId() != subscription) throw new IllegalArgumentException("Task belongs to another schedule");
            return new Prepared(row.status().equals("preparing") ? "pending" : row.status(), null, 0, null);
        }
        var terminal = store.terminal(owner, task);
        if (terminal.isPresent()) {
            if (terminal.get().scheduleId() != subscription) throw new IllegalArgumentException("Task belongs to another schedule");
            String status = terminal.get().status();
            if (status.equals("file_only") && !schedules.validTask(owner, subscription, task)) status = "cancelled";
            return new Prepared(status, null, 0, null, terminal.get().recapUnavailable());
        }
        if (!schedules.validTask(owner, subscription, task)) {
            store.terminal(owner, subscription, task, "cancelled");
            return new Prepared("cancelled", null, 0, null);
        }
        if (schedules.fileOnly(owner, subscription, task)) {
            store.terminal(owner, subscription, task, "file_only");
            return new Prepared("file_only", null, 0, null);
        }
        // Both the legacy bind endpoint and this API must agree on who owns this run.
        // A file-only recovery consumes the claim without starting or billing AI.
        var settings = schedules.claim(owner, subscription, task);
        if (settings.isEmpty()) return new Prepared("cancelled", null, 0, null);
        if (fallback) {
            store.terminal(owner, subscription, task, "file_only", true);
            return new Prepared("file_only", null, 0, null, true);
        }
        if (tooLarge) {
            store.create(owner, task, subscription, settings.get().revision(), settings.get().run().getEpochSecond(), UUID.randomUUID().toString());
            store.failed(owner, task, "too_large");
            return new Prepared("failed", null, 0, null);
        }
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        try {
            String exportId;
            try {
                exportId = vault.register(owner, content);
            } catch (AiVault.Unavailable unavailable) {
                store.create(owner, task, subscription, settings.get().revision(), settings.get().run().getEpochSecond(), UUID.randomUUID().toString());
                store.failed(owner, task, "unavailable");
                return new Prepared("failed", null, 0, null);
            }
            store.create(owner, task, subscription, settings.get().revision(), settings.get().run().getEpochSecond(), exportId);
            return new Prepared("pending", exportId, content.length, settings.get());
        } finally { Arrays.fill(content, (byte) 0); }
    }
}
