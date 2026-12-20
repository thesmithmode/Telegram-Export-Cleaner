package com.tcleaner.bot;

import java.util.Set;

final class ScheduledRecapErrors {
    private static final Set<String> RETRYABLE = Set.of("analysis_timeout", "error_timeout", "error_network", "error_overload");
    private ScheduledRecapErrors() { }
    static boolean retryable(String reason) { return reason != null && RETRYABLE.contains(reason); }
}
