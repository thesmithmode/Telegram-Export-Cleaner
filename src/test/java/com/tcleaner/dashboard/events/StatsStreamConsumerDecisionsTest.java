package com.tcleaner.dashboard.events;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StatsStreamConsumerDecisionsTest {
    @Test
    void unclaimedRecordsIncludeEveryIdForNullOrEmptyClaim() {
        var ids = List.of(RecordId.of("1-0"), RecordId.of("2-0"));
        assertThat(StatsStreamConsumer.unclaimedRecordIds(ids, null)).containsExactly("1-0", "2-0");
        assertThat(StatsStreamConsumer.unclaimedRecordIds(ids, List.of())).containsExactly("1-0", "2-0");
        MapRecord<String, String, String> claimed = StreamRecords.newRecord().in("stream")
                .withId(RecordId.of("1-0")).ofMap(Map.of("payload", "null"));
        assertThat(StatsStreamConsumer.unclaimedRecordIds(ids, List.of(claimed))).containsExactly("2-0");
    }

    @Test
    void recordRetryDelayIsAtLeastOneSecondAfterMinimumIdleRace() {
        assertThat(StatsStreamConsumer.recordRetryDelay(Duration.ofSeconds(30))).isEqualTo(Duration.ofSeconds(1));
        assertThat(StatsStreamConsumer.recordRetryDelay(Duration.ofSeconds(31))).isEqualTo(Duration.ofSeconds(1));
        assertThat(StatsStreamConsumer.recordRetryDelay(Duration.ofSeconds(5))).isEqualTo(Duration.ofSeconds(25));
    }
}
