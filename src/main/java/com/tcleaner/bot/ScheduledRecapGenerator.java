package com.tcleaner.bot;

public interface ScheduledRecapGenerator {
    void start(long owner, long subscriptionId, String taskId, String exportId, int size,
               ScheduledRecaps.Settings settings);
    default boolean active(long owner, String exportId) { return true; }
}
