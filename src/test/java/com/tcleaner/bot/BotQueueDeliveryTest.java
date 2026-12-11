package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotQueueDeliveryTest {

    @Test
    void optionalPositionReadFailureDoesNotLoseAnAlreadyAcceptedExport() {
        var producer = mock(ExportJobProducer.class);
        var messenger = mock(BotMessenger.class);
        var users = mock(BotUserUpserter.class);
        var sessions = new BotSessionRegistry();
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new ExportBotCommandHandler(producer, messenger, i18n,
                new BotKeyboards(i18n), sessions, users, new QueueDisplayBuilder(i18n));
        when(users.resolveLanguage(42L)).thenReturn(BotLanguage.EN);
        when(producer.enqueue(42L, 42L, "fixture", null, null, null,
                i18n.msg(BotLanguage.EN, "bot.button.cancel_export"))).thenReturn("export_fixture");
        when(producer.getUserQueuePosition("export_fixture")).thenThrow(new DataAccessResourceFailureException("offline"));
        when(messenger.sendWithKeyboardGetId(eq(42L), contains("export_fixture"), any())).thenReturn(7);
        when(producer.storeQueueMsgId("export_fixture", 42L, 7)).thenReturn(true);

        commands.handleMessageText(42L, 42L, "@fixture", BotWorkAdmission.IMMEDIATE);
        commands.startExport(42L, 42L, 0, BotWorkAdmission.IMMEDIATE);

        verify(producer).storeQueueMsgId("export_fixture", 42L, 7);
        assertEquals(UserSession.State.IDLE, sessions.get(42L).getState());
    }
}
