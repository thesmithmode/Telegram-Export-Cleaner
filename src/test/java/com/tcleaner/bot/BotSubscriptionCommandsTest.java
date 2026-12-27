package com.tcleaner.bot;

import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BotSubscriptionCommandsTest {

    @Test
    void channelCardCanReceiveAnExplicitReplyWhenForceReplyDeliveryFails() {
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var chats = mock(ChatUpserter.class);
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var commands = new BotSubscriptionCommands(subscriptions, chats,
                mock(ChatRepository.class), users, new ChatEligibilityService(), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(messenger.askSensitiveReply(eq(42L), anyString())).thenReturn(0);
        var sample = publicChat();
        when(messenger.getChatInfo("@sample_channel")).thenReturn(sample);
        when(chats.upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any()))
                .thenReturn(Chat.builder().id(71L).build());

        assertTrue(commands.handle(command(42L, "/subscribe")));
        assertFalse(commands.handle(command(42L, "@ordinary_export")));
        assertFalse(commands.handle(reply(42L, "@ordinary_export", 199)));
        assertTrue(commands.handle(reply(42L, "@sample_channel", 200)));
        verify(chats).upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any());
        assertFalse(commands.handle(reply(42L, "@sample_channel", 200)));
        verify(messenger, never()).deleteSensitiveMessage(42L, 200);
    }

    @Test
    void staleDeleteAfterRestartOffersAButtonToReopenSubscriptions() {
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var commands = new BotSubscriptionCommands(subscriptions, mock(ChatUpserter.class),
                mock(ChatRepository.class), users, new ChatEligibilityService(), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);

        assertTrue(commands.handleCallback(callback(42L, 42L, 200, "subs:123:delete:yes")));
        verify(subscriptions, never()).delete(anyLong());
        verify(messenger).editMessage(eq(42L), eq(200), anyString(), argThat(keyboard ->
                keyboard != null && keyboard.getKeyboard().stream().flatMap(java.util.Collection::stream)
                        .anyMatch(button -> BotSubscriptionCommands.OPEN.equals(button.getCallbackData()))));
    }

    @Test
    void commandCreationRequiresLinkChoiceAndReviewConfirmation() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        ChatFullInfo channelInfo = publicChat();
        when(messenger.getChatInfo("@sample_channel")).thenReturn(channelInfo);
        when(chats.upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any()))
                .thenReturn(Chat.builder().id(71L).build());
        when(subscriptions.createReviewed(42L, 71L, 24, "09:00", true, null))
                .thenReturn(subscription(77L, 42L, 71L, SubscriptionStatus.ACTIVE, 24, "09:00", true));
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(100);

        assertTrue(commands.handle(command(42L, "/subscribe @sample_channel 24 09:00")));
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());

        click(commands, 42L, 100, "links:on");
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
        click(commands, 42L, 100, "create");
        verify(subscriptions).createReviewed(42L, 71L, 24, "09:00", true, null);
    }

    @Test
    void callbacksAreBoundToOwnerAndCurrentScreenMessage() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(anyLong())).thenReturn(com.tcleaner.core.BotLanguage.EN);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of());
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        open(commands, 42L, 200);

        assertTrue(commands.handleCallback(callback(43L, 42L, 200, "subs:" + commands.generationForTest(42L) + ":new")));
        verify(messenger).send(42L, i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.subui.stale"));
        assertTrue(commands.handleCallback(callback(42L, 42L, 199, "subs:" + commands.generationForTest(42L) + ":new")));
    }

    @Test
    void menuCreationWithNoLinksRequiresExplicitReviewAndConfirmation() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of());
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(messenger.askSensitiveReply(eq(42L), anyString())).thenReturn(301);
        ChatFullInfo channelInfo = publicChat();
        when(messenger.getChatInfo("@sample_channel")).thenReturn(channelInfo);
        when(chats.upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any()))
                .thenReturn(Chat.builder().id(71L).build());
        when(subscriptions.createReviewed(42L, 71L, 24, "09:23", false, null))
                .thenReturn(subscription(77L, 42L, 71L, SubscriptionStatus.ACTIVE, 24, "09:23", false));

        open(commands, 42L, 200);
        click(commands, 42L, 200, "new");
        assertTrue(commands.handle(reply(42L, "@sample_channel", 301)));
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
        click(commands, 42L, 200, "period:0");
        click(commands, 42L, 200, "hour:9");
        click(commands, 42L, 200, "minute_start:20");
        click(commands, 42L, 200, "minute:3");
        click(commands, 42L, 200, "links:off");
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
        click(commands, 42L, 200, "create");
        verify(subscriptions).createReviewed(42L, 71L, 24, "09:23", false, null);
    }

    @Test
    void managementCanEditScheduleAndLinksPauseResumeAndConfirmDelete() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var chatsRepository = mock(ChatRepository.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, chatsRepository, users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.EN);
        var active = ChatSubscription.builder().id(77L).botUserId(42L).chatRefId(71L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE)
                .periodHours(24).desiredTimeMsk("09:00").build();
        var paused = ChatSubscription.builder().id(77L).botUserId(42L).chatRefId(71L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.PAUSED)
                .periodHours(48).desiredTimeMsk("11:00").build();
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of(active));
        when(subscriptions.findOwned(42L, 77L)).thenAnswer(invocation -> Optional.of(active));
        when(subscriptions.updateSchedule(42L, 77L, 48, "11:00")).thenReturn(active);
        when(subscriptions.updateLinks(42L, 77L, true)).thenReturn(active);
        org.mockito.Mockito.doAnswer(invocation -> { active.setStatus(com.tcleaner.dashboard.domain.SubscriptionStatus.PAUSED); return paused; })
                .when(subscriptions).pause(77L);
        org.mockito.Mockito.doAnswer(invocation -> { active.setStatus(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE); return active; })
                .when(subscriptions).resume(77L);
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(chatsRepository.findById(71L)).thenReturn(Optional.of(Chat.builder().id(71L)
                .chatIdRaw("@sample_channel").canonicalChatId("sample_channel").build()));

        assertTrue(commands.handle(command(42L, "/subscriptions")));
        click(commands, 42L, 200, "show:77");
        click(commands, 42L, 200, "edit_schedule");
        click(commands, 42L, 200, "period:1");
        click(commands, 42L, 200, "hour:11");
        click(commands, 42L, 200, "minute_start:0");
        click(commands, 42L, 200, "minute:0");
        click(commands, 42L, 200, "save_schedule");
        verify(subscriptions).updateSchedule(42L, 77L, 48, "11:00");

        click(commands, 42L, 200, "edit_links");
        click(commands, 42L, 200, "edit_links:on");
        verify(subscriptions).updateLinks(42L, 77L, true);
        click(commands, 42L, 200, "pause");
        verify(subscriptions).pause(77L);
        click(commands, 42L, 200, "resume");
        verify(subscriptions).resume(77L);
        click(commands, 42L, 200, "delete");
        verify(subscriptions, never()).delete(77L);
        click(commands, 42L, 200, "delete:yes");
        verify(subscriptions).delete(77L);
    }

    @Test
    void channelPromptIgnoresUnrelatedTextAndHasOneReturnAction() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of());
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(messenger.askSensitiveReply(eq(42L), anyString())).thenReturn(301);

        assertTrue(commands.handle(command(42L, "/subscribe")));
        assertFalse(commands.handle(command(42L, "@sample_channel")));
        click(commands, 42L, 200, "back:list");
        long oldGeneration = commands.generationForTest(42L);
        click(commands, 42L, 200, "new");
        assertTrue(commands.handleCallback(callback(42L, 42L, 200, "subs:" + oldGeneration + ":new")));
        click(commands, 42L, 200, "back:list");
        verify(messenger, times(2)).deleteSensitiveMessage(42L, 301);
        verify(messenger, never()).sendWithKeyboard(anyLong(), anyString(), any());
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void invalidChannelReplyCanBeCorrectedAgainstTheRetryPrompt() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, new BotI18n(new BotI18nConfig().botMessageSource()),
                mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(messenger.askSensitiveReply(eq(42L), anyString())).thenReturn(301, 302);
        ChatFullInfo channelInfo = publicChat();
        when(messenger.getChatInfo("@sample_channel")).thenReturn(channelInfo);
        when(chats.upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any()))
                .thenReturn(Chat.builder().id(71L).build());

        assertTrue(commands.handle(command(42L, "/subscribe")));
        assertTrue(commands.handle(reply(42L, "https://t.me/+private", 301)));
        assertTrue(commands.handle(reply(42L, "@sample_channel", 302)));
        verify(messenger).deleteSensitiveMessage(42L, 301);
        verify(messenger).deleteSensitiveMessage(42L, 302);
        verify(messenger).getChatInfo("@sample_channel");
        verify(chats).upsert(eq("sample_channel"), eq("@sample_channel"), isNull(), eq("Sample"), any());
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void fullScheduleLimitReturnsToTheListWithoutStartingAnotherSchedule() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(1));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, new BotI18n(new BotI18nConfig().botMessageSource()),
                mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.EN);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of(
                subscription(77L, 42L, 71L, SubscriptionStatus.ACTIVE, 24, "09:00", false)));
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);

        assertTrue(commands.handle(command(42L, "/subscribe @other_channel 48 10:30")));
        verify(messenger, never()).getChatInfo(anyString());
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void unissuedDeleteConfirmationCannotDeleteFromAnEmptyScreen() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var commands = new BotSubscriptionCommands(subscriptions, mock(ChatUpserter.class),
                mock(ChatRepository.class), users, new ChatEligibilityService(), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.EN);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of());
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        open(commands, 42L, 200);
        String forged = "subs:" + commands.generationForTest(42L) + ":delete:yes";

        assertTrue(commands.handleCallback(callback(42L, 42L, 200, forged)));
        verify(subscriptions, never()).delete(anyLong());
    }

    @Test
    void legacyManagementCommandsStillRouteThroughOwnedScreensAndConfirmDeletion() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, mock(ChatUpserter.class),
                mock(ChatRepository.class), users, new ChatEligibilityService(), messenger, i18n,
                mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.EN);
        var active = subscription(77L, 42L, 71L, SubscriptionStatus.ACTIVE, 24, "09:00", false);
        var paused = subscription(77L, 42L, 71L, SubscriptionStatus.PAUSED, 24, "09:00", false);
        when(subscriptions.findOwned(42L, 77L)).thenAnswer(invocation -> Optional.of(active));
        when(subscriptions.updateSchedule(42L, 77L, 48, "11:00")).thenReturn(active);
        org.mockito.Mockito.doAnswer(invocation -> { active.setStatus(SubscriptionStatus.PAUSED); return paused; })
                .when(subscriptions).pause(77L);
        org.mockito.Mockito.doAnswer(invocation -> { active.setStatus(SubscriptionStatus.ACTIVE); return active; })
                .when(subscriptions).resume(77L);
        when(subscriptions.listForUser(42L)).thenReturn(java.util.List.of(active));
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(420);

        assertTrue(commands.handle(command(42L, "/subscriptions show 77")));
        assertTrue(commands.handle(command(42L, "/subscriptions edit 77 48 11:00")));
        click(commands, 42L, 420, "save_schedule");
        verify(subscriptions).updateSchedule(42L, 77L, 48, "11:00");
        assertTrue(commands.handle(command(42L, "/subscriptions pause 77")));
        verify(subscriptions).pause(77L);
        assertTrue(commands.handle(command(42L, "/subscriptions resume 77")));
        verify(subscriptions).resume(77L);
        assertTrue(commands.handle(command(42L, "/subscriptions delete 77")));
        verify(subscriptions, never()).delete(77L);
        click(commands, 42L, 420, "delete:yes");
        verify(subscriptions).delete(77L);
    }

    @Test
    void malformedAndForeignSubscriptionTargetsReportErrorsWithoutCreating() {
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var chats = mock(ChatUpserter.class);
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var commands = new BotSubscriptionCommands(subscriptions, chats, mock(ChatRepository.class), users,
                new ChatEligibilityService(), messenger, i18n, mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.EN);
        when(subscriptions.findOwned(42L, 77L)).thenReturn(Optional.empty());
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(420);

        assertTrue(commands.handle(command(42L, "/subscriptions show 77")));
        verify(messenger).send(42L, i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.subscription.not_found"));
        assertTrue(commands.handle(command(42L, "/subscriptions show not-a-number")));
        verify(messenger).send(42L, i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.subscription.manage_usage"));
        assertTrue(commands.handle(command(42L, "/subscribe https://t.me/+private 24 09:00")));
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    private static void open(BotSubscriptionCommands commands,long owner,int messageId) {
        assertTrue(commands.handleCallback(callback(owner, owner, messageId, BotSubscriptionCommands.OPEN)));
    }
    private static void click(BotSubscriptionCommands commands,long owner,int messageId,String action) {
        String data="subs:"+commands.generationForTest(owner)+":"+action;
        assertTrue(commands.handleCallback(callback(owner, owner, messageId, data)));
    }
    private static CallbackQuery callback(long owner,long chatId,int messageId,String data) {
        var message=mock(Message.class);
        when(message.getChatId()).thenReturn(chatId);
        when(message.getMessageId()).thenReturn(messageId);
        var callback=mock(CallbackQuery.class);
        when(callback.getId()).thenReturn("cb-1");
        when(callback.getFrom()).thenReturn(User.builder().id(owner).firstName("User").isBot(false).build());
        when(callback.getMessage()).thenReturn(message);
        when(callback.getData()).thenReturn(data);
        return callback;
    }
    private static Message command(long owner,String text) {
        var message=mock(Message.class);
        when(message.hasText()).thenReturn(true); when(message.getText()).thenReturn(text);
        when(message.getFrom()).thenReturn(User.builder().id(owner).firstName("User").isBot(false).build());
        when(message.getChatId()).thenReturn(owner);
        return message;
    }
    private static Message reply(long owner,String text,int promptId) {
        var message=command(owner,text);
        var prompt=mock(Message.class);
        when(prompt.getMessageId()).thenReturn(promptId);
        when(message.getReplyToMessage()).thenReturn(prompt);
        return message;
    }
    private static ChatFullInfo publicChat() {
        var info=mock(ChatFullInfo.class);
        when(info.getType()).thenReturn("supergroup"); when(info.getTitle()).thenReturn("Sample");
        return info;
    }
    private static ChatSubscription subscription(long id,long owner,long chatRef,SubscriptionStatus status,
                                                  int period,String time,boolean preserveLinks) {
        return ChatSubscription.builder().id(id).botUserId(owner).chatRefId(chatRef).status(status)
                .periodHours(period).desiredTimeMsk(time).preserveLinks(preserveLinks).build();
    }

    @Test
    void channelSelectionCleansOnlyStandaloneRepliesAndKeepsTheCard() {
        var users = mock(BotUserUpserter.class);
        var messenger = mock(BotMessenger.class);
        var subscriptions = mock(SubscriptionService.class);
        when(subscriptions.scheduleAllowance(42L)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        var commands = new BotSubscriptionCommands(subscriptions, mock(ChatUpserter.class),
                mock(ChatRepository.class), users, new ChatEligibilityService(), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotKeyboards.class));
        when(users.resolveLanguage(42L)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(200);
        when(messenger.askSensitiveReply(eq(42L), anyString())).thenReturn(301, 302, 303, 304);
        when(messenger.deleteSensitiveMessage(42L, 404)).thenReturn(true);
        when(messenger.tryEditMessage(eq(42L), eq(200), anyString(), any())).thenReturn(true);
        assertTrue(commands.handle(command(42L, "/subscribe")));
        var prose = reply(42L, "This message should stay", 301);
        when(prose.getMessageId()).thenReturn(401);
        assertTrue(commands.handle(prose));
        var card = reply(42L, "https://t.me/+private", 302);
        when(card.getMessageId()).thenReturn(200);
        assertTrue(commands.handle(card));
        var address = reply(42L, "https://t.me/+private", 303);
        when(address.getMessageId()).thenReturn(404);
        assertTrue(commands.handle(address));
        verify(messenger, never()).deleteSensitiveMessage(42L, 401);
        verify(messenger, never()).deleteSensitiveMessage(42L, 200);
        verify(messenger).deleteSensitiveMessage(42L, 404);
        verify(messenger).tryEditMessage(eq(42L), eq(200), anyString(), any());
        assertFalse(commands.handle(address));
    }
}
