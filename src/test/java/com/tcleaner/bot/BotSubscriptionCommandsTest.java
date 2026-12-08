package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    @Test
    void onlyOwnerCanReadOrChangeSubscription() {
        var repository = mock(ChatSubscriptionRepository.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = mock(BotI18n.class);
        var commands = new BotSubscriptionCommands(new SubscriptionService(repository),
                mock(ChatUpserter.class), users, new ChatEligibilityService(), messenger, i18n);
        var subscription = ChatSubscription.builder().id(77L).botUserId(42L).chatRefId(71L)
                .status(SubscriptionStatus.ACTIVE).periodHours(24).desiredTimeMsk("09:00").build();
        when(repository.findById(77L)).thenReturn(Optional.of(subscription));
        when(repository.save(subscription)).thenReturn(subscription);
        when(users.getLanguage(42L)).thenReturn(Optional.empty());
        when(users.getLanguage(43L)).thenReturn(Optional.empty());

        assertTrue(commands.handle(command(43L, "/subscriptions show 77")));
        assertTrue(commands.handle(command(43L, "/subscriptions edit 77 48 11:00")));
        assertTrue(commands.handle(command(43L, "/subscriptions pause 77")));
        assertTrue(commands.handle(command(43L, "/subscriptions delete 77")));
        verify(repository, never()).save(subscription);
        verify(repository, never()).deleteById(77L);
        verify(i18n, never()).msg((BotLanguage) null, "bot.subscription.details", "77", "71", 24, "09:00",
                SubscriptionStatus.ACTIVE);

        assertTrue(commands.handle(command(42L, "/subscriptions show 77")));
        verify(i18n).msg((BotLanguage) null, "bot.subscription.details", "77", "71", 24, "09:00", SubscriptionStatus.ACTIVE);
        assertTrue(commands.handle(command(42L, "/subscriptions edit 77 48 11:00")));
        assertTrue(commands.handle(command(42L, "/subscriptions pause 77")));
        assertTrue(commands.handle(command(42L, "/subscriptions resume 77")));
        verify(i18n).msg((BotLanguage) null, "bot.subscription.details", "77", "71", 48, "11:00", SubscriptionStatus.PAUSED);
        assertTrue(commands.handle(command(42L, "/subscriptions delete 77")));
        verify(repository).deleteById(77L);
    }

    @Test
    void rejectsInvalidTargetsSchedulesAndConflictsAndLetsOtherInputPass() {
        var repository = mock(ChatSubscriptionRepository.class);
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(new SubscriptionService(repository), chats,
                users, new ChatEligibilityService(), messenger, i18n);
        when(users.getLanguage(42L)).thenReturn(Optional.of("en"));
        var privateChat = mock(ChatFullInfo.class);
        when(privateChat.getType()).thenReturn("private");
        when(messenger.getChatInfo("@private_chat")).thenReturn(privateChat);
        var publicChat = mock(ChatFullInfo.class);
        when(publicChat.getType()).thenReturn("supergroup");
        when(publicChat.getTitle()).thenReturn("Fixture");
        when(messenger.getChatInfo("@sample_chat")).thenReturn(publicChat);
        when(chats.upsert(eq("sample_chat"), eq("@sample_chat"), isNull(), eq("Fixture"), any()))
                .thenReturn(Chat.builder().id(71L).build());

        assertFalse(commands.handle(mock(Message.class)));
        assertFalse(commands.handle(command(42L, "@sample_chat")));
        assertTrue(commands.handle(command(42L, "/subscribe")));
        assertTrue(commands.handle(command(42L, "/subscribe https://t.me/+private 24 09:00")));
        assertTrue(commands.handle(command(42L, "/subscribe @private_chat 24 09:00")));
        assertTrue(commands.handle(command(42L, "/subscribe @sample_chat 25 09:00")));
        verify(messenger, org.mockito.Mockito.times(2)).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.usage"));
        verify(messenger, org.mockito.Mockito.times(2)).send(42L,
                i18n.msg(BotLanguage.EN, "bot.error.private_chat_forbidden"));

        when(repository.findByBotUserIdAndStatus(42L, SubscriptionStatus.ACTIVE))
                .thenReturn(Optional.of(ChatSubscription.builder().id(77L).build()));
        assertTrue(commands.handle(command(42L, "/subscribe @sample_chat 24 09:00")));
        verify(messenger).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.conflict"));
        verify(repository, never()).save(any());
    }

    @Test
    void listsOnlyCurrentSubscriptionsAndExplainsInvalidActions() {
        var repository = mock(ChatSubscriptionRepository.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(new SubscriptionService(repository), mock(ChatUpserter.class),
                users, new ChatEligibilityService(), messenger, i18n);
        when(users.getLanguage(42L)).thenReturn(Optional.of("en"));
        var archived = ChatSubscription.builder().id(71L).botUserId(42L).chatRefId(35L)
                .status(SubscriptionStatus.ARCHIVED).periodHours(24).desiredTimeMsk("09:00").build();
        var active = ChatSubscription.builder().id(77L).botUserId(42L).chatRefId(36L)
                .status(SubscriptionStatus.ACTIVE).periodHours(48).desiredTimeMsk("10:00").build();
        when(repository.findAllByBotUserId(42L)).thenReturn(List.of(archived, active));
        when(repository.findById(71L)).thenReturn(Optional.of(archived));
        assertTrue(commands.handle(command(42L, "/subscriptions")));
        verify(messenger).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.details",
                "77", "36", 48, "10:00", SubscriptionStatus.ACTIVE));
        verify(messenger, never()).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.details",
                "71", "35", 24, "09:00", SubscriptionStatus.ARCHIVED));
        assertTrue(commands.handle(command(42L, "/subscriptions pause 71")));
        verify(messenger).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.not_found"));
        assertTrue(commands.handle(command(42L, "/subscriptions resume 71")));
        verify(messenger).send(42L, i18n.msg(BotLanguage.EN, "bot.subscription.conflict"));
        assertTrue(commands.handle(command(42L, "/subscriptions pause")));
        assertTrue(commands.handle(command(42L, "/subscriptions edit 77")));
        assertTrue(commands.handle(command(42L, "/subscriptions unknown 77")));
        verify(messenger, org.mockito.Mockito.times(4)).send(42L,
                i18n.msg(BotLanguage.EN, "bot.subscription.manage_usage"));
        verify(repository, never()).save(any());
    }

    private Message command(long owner, String text) {
        var message = mock(Message.class);
        when(message.hasText()).thenReturn(true);
        when(message.getText()).thenReturn(text);
        when(message.getFrom()).thenReturn(User.builder().id(owner).firstName("Sample").isBot(false).build());
        when(message.getChatId()).thenReturn(owner);
        return message;
    }
}
