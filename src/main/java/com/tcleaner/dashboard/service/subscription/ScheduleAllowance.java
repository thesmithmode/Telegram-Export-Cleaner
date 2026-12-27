package com.tcleaner.dashboard.service.subscription;

import java.util.OptionalInt;

public record ScheduleAllowance(OptionalInt limit) {
    public ScheduleAllowance {
        java.util.Objects.requireNonNull(limit);
    }

    public static ScheduleAllowance limited(int limit) {
        return new ScheduleAllowance(OptionalInt.of(limit));
    }

    public static ScheduleAllowance unbounded() {
        return new ScheduleAllowance(OptionalInt.empty());
    }

    public boolean unlimited() {
        return limit.isEmpty();
    }

    public boolean canAdd(long active) {
        return unlimited() || active < limit.getAsInt();
    }
}
