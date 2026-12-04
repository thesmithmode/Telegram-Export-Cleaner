package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotExportStatusNotifierTest {

    @Test
    void cancellationEditsTaskMessageOnlyAfterTerminalEvent() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_1"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 77));
        when(userUpserter.resolveLanguage(42L)).thenReturn(BotLanguage.RU);

        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        notifier.handle(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId("export_1")
                .botUserId(42L)
                .build());

        verify(messenger).editMessageWithoutKeyboard(123L, 77, "✅ Экспорт export_1 отменён.");
    }

    @Test
    void completionUpdatesTaskMessageAndRemovesCancelButton() {
        ExportJobProducer producer = mock(ExportJobProducer.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotUserUpserter userUpserter = mock(BotUserUpserter.class);
        when(producer.getQueueMessageRef("export_2"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 78));
        when(userUpserter.resolveLanguage(123L)).thenReturn(BotLanguage.RU);

        BotExportStatusNotifier notifier = new BotExportStatusNotifier(
                producer, messenger, new BotI18n(messageSource()), userUpserter);
        notifier.handle(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId("export_2")
                .build());

        verify(messenger).editMessageWithoutKeyboard(123L, 78, "✅ Экспорт export_2 завершён.");
    }

    private static ReloadableResourceBundleMessageSource messageSource() {
        ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasename("classpath:bot_messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        source.setDefaultLocale(Locale.ENGLISH);
        return source;
    }
}
