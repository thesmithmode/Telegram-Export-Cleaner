package com.tcleaner.bot;

import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotSubscriptionCommandsTest {

    @Test
    void createsSubscriptionForSenderOfTelegramUpdate() {
        var subscriptions = mock(SubscriptionService.class);
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = mock(BotI18n.class);
        var commands = new BotSubscriptionCommands(subscriptions, chats, users,
                new ChatEligibilityService(), messenger, i18n);
        var message = mock(Message.class);
        var chat = mock(Chat.class);
        when(message.hasText()).thenReturn(true);
        when(message.getText()).thenReturn("/subscribe @sample_channel 24 09:00");
        when(message.getFrom()).thenReturn(User.builder().id(42L).firstName("Sample").isBot(false).build());
        when(message.getChatId()).thenReturn(42L);
        when(users.getLanguage(42L)).thenReturn(Optional.empty());
        when(chat.getId()).thenReturn(71L);
        when(chats.upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), isNull(), any()))
                .thenReturn(chat);

        assertTrue(commands.handle(message));

        verify(subscriptions).create(42L, 71L, 24, "09:00", null);
    }
}
