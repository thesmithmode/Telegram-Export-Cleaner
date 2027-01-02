package com.tcleaner.bot;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExportJobProducerTest {
    @Test
    void malformedAndMissingQueueSizesAreZero() {
        assertThat(QueueSizes.queueSize(null)).isZero();
        assertThat(QueueSizes.queueSize("not-a-number")).isZero();
        assertThat(QueueSizes.queueSize(3L)).isEqualTo(3);
    }

    @Test
    void aMissingQueueSizeDoesNotHideTheOtherQueue() {
        assertThat(QueueSizes.sumQueueSizes(null, 3L)).isEqualTo(3);
        assertThat(QueueSizes.sumQueueSizes(2L, null)).isEqualTo(2);
    }
}
