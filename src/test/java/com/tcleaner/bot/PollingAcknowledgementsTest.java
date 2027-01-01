package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.Update;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PollingAcknowledgementsTest {

    private static Update update(int id) {
        Update update = new Update();
        update.setUpdateId(id);
        return update;
    }

    @Test
    void laterCompletionDoesNotAcknowledgeAnEarlierInFlightUpdate() {
        var tracker = new PollingAcknowledgements();
        tracker.register(List.of(update(16), update(19)));
        tracker.finished(19);

        assertThat(tracker.nextRequest(19).getOffset()).isEqualTo(1);

        tracker.finished(16);
        assertThat(tracker.nextRequest(19).getOffset()).isEqualTo(20);
    }

    @Test
    void handlesIrregularIdsDuplicateRegistrationAndUnknownCompletions() {
        var tracker = new PollingAcknowledgements();
        tracker.register(List.of(update(100), update(101), update(107)));
        tracker.finished(101);
        tracker.register(List.of(update(101), new Update()));
        tracker.finished(null);
        tracker.finished(102);
        tracker.finished(100);
        assertThat(tracker.nextRequest(101).getOffset()).isEqualTo(102);
        tracker.finished(107);
        tracker.register(List.of(update(107)));
        tracker.finished(107);
        assertThat(tracker.nextRequest(107).getOffset()).isEqualTo(108);
    }

    @Test
    void registeredPollingTransportUsesTheProcessedWatermark() throws Exception {
        var bot = new ExportBot("synthetic", "https://example.test/mini-app", null, null, null,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), null, null, null);
        var urls = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(org.telegram.telegrambots.meta.TelegramUrl.class);
        var tracker = (PollingAcknowledgements) org.springframework.test.util.ReflectionTestUtils
                .getField(bot, "pollingAcknowledgements");
        tracker.register(List.of(update(50), update(51)));
        tracker.finished(51);

        try (var application = new org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication()) {
            // Register the real session without starting network polling.
            application.stop();
            new BotConfig().telegramBotInitializer(application, bot, urls).afterPropertiesSet();
            var sessions = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils
                    .getField(application, "botSessions");
            var session = (org.telegram.telegrambots.longpolling.BotSession) sessions.get("synthetic");
            assertThat(session.isRunning()).isFalse();
            assertThat(session.getUpdatesConsumer()).isSameAs(bot);
            session.getLastReceivedUpdate().set(51);
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(tracker, "transportCursor"))
                    .isSameAs(session.getLastReceivedUpdate());
            var generator = session.getGetUpdatesGenerator();
            assertThat(generator.apply(51).getOffset()).isEqualTo(1);
            tracker.finished(50);
            assertThat(generator.apply(51).getOffset()).isEqualTo(52);
        } finally {
            bot.shutdownUpdates();
        }
    }

    @Test
    void restartDoesNotAcknowledgeUpdatesKeptOnlyInThePreviousProcessesMemory() {
        var previous = new PollingAcknowledgements();
        previous.register(List.of(update(10), update(11)));
        previous.finished(10);
        assertThat(previous.nextRequest(10).getOffset()).isEqualTo(11);

        var restarted = new PollingAcknowledgements();
        assertThat(restarted.nextRequest(0).getOffset()).isEqualTo(1);
        restarted.register(List.of(update(11)));
        restarted.finished(11);
        assertThat(restarted.nextRequest(11).getOffset()).isEqualTo(12);
    }
}
