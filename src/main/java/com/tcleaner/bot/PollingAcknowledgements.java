package com.tcleaner.bot;

import org.telegram.telegrambots.longpolling.util.DefaultGetUpdatesGenerator;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;

import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

final class PollingAcknowledgements {

    // Telegram retains updates for at most 24h and may reseed IDs after a week.
    // Forget a settled epoch strictly between these boundaries, not on a short outage.
    private static final long IDLE_CURSOR_NANOS = TimeUnit.DAYS.toNanos(2);
    private static final long PENDING_REPOLL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private final DefaultGetUpdatesGenerator generator = new DefaultGetUpdatesGenerator();
    private final TreeMap<Integer, Boolean> pending = new TreeMap<>();
    private volatile int acknowledged;
    private final LongSupplier nanoTime;
    private AtomicInteger transportCursor;
    private long lastNewUpdate;

    PollingAcknowledgements() {
        this(System::nanoTime);
    }

    PollingAcknowledgements(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    synchronized void bindTransportCursor(AtomicInteger cursor) {
        this.transportCursor = cursor;
    }

    // Register the whole response before dispatching. A fast later update,
    // such as /cancel, must not acknowledge an unfinished earlier update.
    synchronized void register(List<Update> batch) {
        for (Update update : batch) {
            Integer id = update.getUpdateId();
            if (id != null && id > acknowledged && pending.putIfAbsent(id, false) == null) {
                lastNewUpdate = nanoTime.getAsLong();
            }
        }
    }

    synchronized void finished(Integer id) {
        if (id == null || pending.replace(id, true) == null) {
            return;
        }
        // IDs can have gaps. Only the order of updates actually returned by
        // Telegram matters. No message bodies or credentials are persisted.
        while (!pending.isEmpty() && pending.firstEntry().getValue()) {
            acknowledged = pending.pollFirstEntry().getKey();
        }
    }

    private synchronized boolean forgetExpiredCursor(int received) {
        if (received <= 0 || received != acknowledged || !pending.isEmpty() || transportCursor == null
                || nanoTime.getAsLong() - lastNewUpdate < IDLE_CURSOR_NANOS) return false;
        // BotSession also filters the response against this same atomic value.
        // Never overwrite a concurrently advanced transport cursor.
        if (!transportCursor.compareAndSet(received, 0)) return false;
        acknowledged = 0;
        return true;
    }

    GetUpdates nextRequest(int received) {
        if (forgetExpiredCursor(received)) return generator.apply(0);
        if (received > acknowledged) {
            // Telegram can immediately return the unacknowledged prefix again.
            // Throttle that path while still polling for newly arrived /cancel.
            LockSupport.parkNanos(PENDING_REPOLL_NANOS);
        }
        return generator.apply(acknowledged);
    }
}
