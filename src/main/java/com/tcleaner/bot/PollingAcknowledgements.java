package com.tcleaner.bot;

import org.telegram.telegrambots.longpolling.util.DefaultGetUpdatesGenerator;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;

import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

final class PollingAcknowledgements {

    private static final long PENDING_REPOLL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private final DefaultGetUpdatesGenerator generator = new DefaultGetUpdatesGenerator();
    private final TreeMap<Integer, Boolean> pending = new TreeMap<>();
    private volatile int acknowledged;

    // Register the whole response before dispatching. A fast later update,
    // such as /cancel, must not acknowledge an unfinished earlier update.
    synchronized void register(List<Update> batch) {
        for (Update update : batch) {
            Integer id = update.getUpdateId();
            if (id != null && id > acknowledged) {
                pending.putIfAbsent(id, false);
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

    GetUpdates nextRequest(int received) {
        if (received > acknowledged) {
            // Telegram can immediately return the unacknowledged prefix again.
            // Throttle that path while still polling for newly arrived /cancel.
            LockSupport.parkNanos(PENDING_REPOLL_NANOS);
        }
        return generator.apply(acknowledged);
    }
}
