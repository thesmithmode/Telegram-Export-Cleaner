package com.tcleaner.dashboard.web;

import java.math.BigInteger;
import java.util.List;

/** Computes compensation after paid intervals have been resolved. */
final class CompensationCalculator {
    private static final BigInteger PERIOD = BigInteger.valueOf(2_592_000);
    record Interval(long start, long end, int quota) {
        Interval {
            if (start >= end || quota < 0) throw new IllegalArgumentException("Invalid paid interval");
        }
    }
    private CompensationCalculator() { }
    static long calculate(long start, long end, List<Interval> intervals) {
        if (start >= end) throw new IllegalArgumentException("Invalid outage interval");
        BigInteger numerator = BigInteger.ZERO;
        for (Interval interval : intervals) {
            long left = Math.max(start, interval.start());
            long right = Math.min(end, interval.end());
            if (left < right) {
                BigInteger seconds = BigInteger.valueOf(right).subtract(BigInteger.valueOf(left));
                numerator = numerator.add(seconds.multiply(BigInteger.valueOf(interval.quota())).shiftLeft(1));
            }
        }
        return numerator.add(PERIOD.divide(BigInteger.TWO)).divide(PERIOD).longValueExact();
    }
}
