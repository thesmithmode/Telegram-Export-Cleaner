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
        var application = org.mockito.Mockito.mock(
                org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication.class);
        var bot = org.mockito.Mockito.mock(ExportBot.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<org.telegram.telegrambots.meta.TelegramUrl> urls =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        var tracker = new PollingAcknowledgements();
        tracker.register(List.of(update(50), update(51)));
        tracker.finished(51);

        var session = org.mockito.Mockito.mock(org.telegram.telegrambots.longpolling.BotSession.class);
        var transportCursor = new java.util.concurrent.atomic.AtomicInteger(51);
        org.mockito.Mockito.when(session.getLastReceivedUpdate()).thenReturn(transportCursor);
        org.mockito.Mockito.when(application.registerBot(org.mockito.ArgumentMatchers.eq("synthetic"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.same(bot))).thenReturn(session);
        org.mockito.Mockito.when(bot.getBotToken()).thenReturn("synthetic");
        org.mockito.Mockito.when(bot.getUpdatesConsumer()).thenReturn(bot);
        org.mockito.Mockito.when(bot.nextUpdatesRequest(51)).thenAnswer(x -> tracker.nextRequest(51));

        new BotConfig().telegramBotInitializer(application, bot, urls).afterPropertiesSet();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.function.Function<Integer,
                org.telegram.telegrambots.meta.api.methods.updates.GetUpdates>> generator =
                org.mockito.ArgumentCaptor.forClass(java.util.function.Function.class);
        org.mockito.Mockito.verify(application).registerBot(org.mockito.ArgumentMatchers.eq("synthetic"),
                org.mockito.ArgumentMatchers.any(), generator.capture(), org.mockito.ArgumentMatchers.same(bot));
        org.mockito.Mockito.verify(bot).bindPollingCursor(transportCursor);
        assertThat(generator.getValue().apply(51).getOffset()).isEqualTo(1);
        tracker.finished(50);
        assertThat(generator.getValue().apply(51).getOffset()).isEqualTo(52);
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
