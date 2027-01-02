package com.tcleaner.bot;

final class QueueSizes {
    private QueueSizes() { }

    static long queueSize(Object size) {
        return size instanceof Number number ? number.longValue() : 0L;
    }

    static long sumQueueSizes(Long first, Long second) {
        return queueSize(first) + queueSize(second);
    }
}
