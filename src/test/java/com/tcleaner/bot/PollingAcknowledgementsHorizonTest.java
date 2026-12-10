package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Models Telegram's 100-update GetUpdates limit together with the pinned
 * telegrambots-longpolling 9.5.0 BotSession behavior: it remembers the largest
 * ID received and filters repeated IDs locally, while the supplied generator
 * continues to determine the request offset.
 */
class PollingAcknowledgementsHorizonTest {

    @Test
    void unfinishedOldUpdateHoldsThe100UpdateWindowUntilItFinishes() {
        var api = new FakeTelegramGetUpdatesApi(101);
        var acknowledgements = new PollingAcknowledgements();
        int botSessionLastReceived = 0;

        // First API response is the first 100 pending updates. Hold update 1
        // in flight and finish all later updates out of order.
        List<Update> firstBatch = poll(api, acknowledgements, botSessionLastReceived);
        botSessionLastReceived = maxUpdateId(firstBatch, botSessionLastReceived);
        assertThat(firstBatch).extracting(Update::getUpdateId).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(1, 100).boxed().toList());
        acknowledgements.register(firstBatch);
        for (int id = 2; id <= 100; id++) {
            acknowledgements.finished(id);
        }

        // The unacknowledged offset remains 1. Telegram therefore repeats the
        // same oldest 100; BotSession 9.5.0 filters those already-received IDs,
        // so update 101 cannot yet reach the consumer.
        List<Update> repeated = poll(api, acknowledgements, botSessionLastReceived);
        assertThat(repeated).isEmpty();
        assertThat(api.lastRawResponseIds()).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(1, 100).boxed().toList());
        assertThat(api.lastOffset()).isEqualTo(1);

        // Once the oldest processing future completes, the contiguous
        // acknowledgement watermark advances through update 100. The next
        // request acknowledges that prefix and brings update 101 into view.
        acknowledgements.finished(1);
        List<Update> recovered = poll(api, acknowledgements, botSessionLastReceived);
        assertThat(api.lastOffset()).isEqualTo(101);
        assertThat(recovered).extracting(Update::getUpdateId).containsExactly(101);
    }

    private static List<Update> poll(FakeTelegramGetUpdatesApi api,
                                    PollingAcknowledgements acknowledgements,
                                    int botSessionLastReceived) {
        GetUpdates request = acknowledgements.nextRequest(botSessionLastReceived);
        List<Update> rawResponse = api.getUpdates(request);
        // BotSession filters duplicates against lastReceivedUpdate before it
        // invokes LongPollingUpdateConsumer.consume(...).
        return rawResponse.stream()
                .filter(update -> update.getUpdateId() > botSessionLastReceived)
                .toList();
    }

    private static int maxUpdateId(List<Update> updates, int fallback) {
        return updates.stream().mapToInt(Update::getUpdateId).max().orElse(fallback);
    }

    /** In-memory fake for GetUpdates' offset acknowledgement and 100-item cap. */
    private static final class FakeTelegramGetUpdatesApi {
        private final List<Update> pending = new ArrayList<>();
        private List<Integer> lastRawResponseIds = List.of();
        private int lastOffset;

        private FakeTelegramGetUpdatesApi(int count) {
            for (int id = 1; id <= count; id++) {
                Update update = new Update();
                update.setUpdateId(id);
                pending.add(update);
            }
        }

        private List<Update> getUpdates(GetUpdates request) {
            lastOffset = request.getOffset();
            // Telegram confirms every update with ID below the supplied offset.
            pending.removeIf(update -> update.getUpdateId() < lastOffset);
            List<Update> response = pending.stream()
                    .filter(update -> update.getUpdateId() >= lastOffset)
                    .limit(100)
                    .toList();
            lastRawResponseIds = response.stream().map(Update::getUpdateId).toList();
            return response;
        }

        private List<Integer> lastRawResponseIds() {
            return lastRawResponseIds;
        }

        private int lastOffset() {
            return lastOffset;
        }
    }
}
