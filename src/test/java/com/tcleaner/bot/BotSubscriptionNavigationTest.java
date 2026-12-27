package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotSubscriptionNavigationTest {
    private static final long OWNER = 41L;
    private static final int MENU_MESSAGE = 101;
    private static final int REPLY_MESSAGE = 102;

    private final SubscriptionService subscriptions = mock(SubscriptionService.class);
    private final ChatUpserter chats = mock(ChatUpserter.class);
    private final ChatRepository chatRepository = mock(ChatRepository.class);
    private final BotUserUpserter users = mock(BotUserUpserter.class);
    private final BotMessenger messenger = mock(BotMessenger.class);
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());
    private final BotSubscriptionCommands commands = new BotSubscriptionCommands(subscriptions, chats,
            chatRepository, users, new ChatEligibilityService(), messenger, i18n, new BotKeyboards(i18n));
    private final BotSessionRegistry sessions = new BotSessionRegistry();
    private final User owner = User.builder().id(OWNER).firstName("Test").isBot(false).build();
    private InlineKeyboardMarkup markup;
    private String text;

    @BeforeEach
    void configureTelegram() {
        ReflectionTestUtils.setField(commands, "sessions", sessions);
        when(subscriptions.scheduleAllowance(OWNER)).thenReturn(SubscriptionService.ScheduleAllowance.limited(5));
        when(users.resolveLanguage(OWNER)).thenReturn(BotLanguage.RU);
        when(messenger.tryEditMessage(anyLong(), anyInt(), anyString(), any())).thenAnswer(invocation -> {
            text = invocation.getArgument(2);
            markup = invocation.getArgument(3);
            return true;
        });
        when(messenger.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenAnswer(invocation -> {
            text = invocation.getArgument(1);
            markup = invocation.getArgument(2);
            return MENU_MESSAGE;
        });
        when(messenger.askSensitiveReply(anyLong(), anyString())).thenReturn(REPLY_MESSAGE);
        doAnswer(invocation -> {
            text = invocation.getArgument(2);
            markup = invocation.getArgument(3);
            return MENU_MESSAGE;
        }).when(messenger).editMessage(anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void unlimitedSchedulesKeepCreationAvailableAtOneAndOneHundred() {
        when(subscriptions.scheduleAllowance(OWNER)).thenReturn(SubscriptionService.ScheduleAllowance.unbounded());
        for (int count : List.of(1, 100)) {
            var active = java.util.stream.LongStream.range(0, count)
                    .mapToObj(id -> ChatSubscription.builder().id(id + 1).chatRefId(id + 1).status(SubscriptionStatus.ACTIVE).build()).toList();
            when(subscriptions.listForUser(OWNER)).thenReturn(active);
            push(BotSubscriptionCommands.OPEN);
            assertThat(text).contains(i18n.msg(BotLanguage.RU, "bot.subui.usage_unlimited", count));
            assertThat(text).doesNotContain(i18n.msg(BotLanguage.RU, "bot.subui.limit"));
            assertThat(labels()).contains(i18n.msg(BotLanguage.RU, "bot.subui.new"))
                    .doesNotContain(i18n.msg(BotLanguage.RU, "bot.subui.plans"));
            click(i18n.msg(BotLanguage.RU, "bot.subui.new"));
            assertThat(text).isEqualTo(i18n.msg(BotLanguage.RU, "bot.subui.channel"));
        }
    }

    @Test
    void mainMenuClosesSubscriptionDraftAndInvalidatesItsReplyAndButtons() {
        push(BotSubscriptionCommands.OPEN);
        click("➕ Добавить расписание");
        String old = markup.getKeyboard().getFirst().getFirst().getCallbackData();
        click(i18n.msg(BotLanguage.RU, "bot.button.main_menu"));
        assertThat(labels()).contains(i18n.msg(BotLanguage.RU, "bot.subui.open"));
        assertThat(commands.handle(reply("@channel_new", OWNER, REPLY_MESSAGE))).isFalse();
        assertThat(sessions.get(OWNER).panelId()).isEqualTo(MENU_MESSAGE);
        push(old);
        assertThat(labels()).doesNotContain(i18n.msg(BotLanguage.RU, "bot.button.new_export"));
        verify(messenger).deleteSensitiveMessage(OWNER, REPLY_MESSAGE);
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void topicIsVisibleInSubscriptionReview() {
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).topicId(371).build());
        assertThat(commands.handle(message("/subscribe https://t.me/channel_new/371 48 09:47", OWNER))).isTrue();
        click("🔗 Сохранять ссылки");
        assertThat(text).contains("@channel_new/371");
    }

    @Test
    void storedTopicIsVisibleInTheListCardAndDeletionConfirmation() {
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(active));
        when(subscriptions.findOwned(OWNER, active.getId())).thenReturn(Optional.of(active));
        when(chatRepository.findById(active.getChatRefId())).thenReturn(Optional.of(
                Chat.builder().chatIdRaw("https://t.me/channel_new/371").topicId(371).build()));
        push(BotSubscriptionCommands.OPEN);
        assertThat(labels()).contains("🟢 @channel_new/371");
        click("🟢 @channel_new/371");
        assertThat(text).contains("@channel_new/371").doesNotContain("/371/371");
        click("🗑 Удалить");
        assertThat(text).contains("@channel_new/371");
    }

    @Test
    void pausedSubscriptionRemainsAvailableAndNewScheduleCanBeCancelled() {
        var paused = saved(SubscriptionStatus.PAUSED);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(paused));
        when(subscriptions.findOwned(OWNER, paused.getId())).thenReturn(Optional.of(paused));
        when(chatRepository.findById(paused.getChatRefId())).thenReturn(Optional.of(
                Chat.builder().chatIdRaw("https://t.me/older_chat").build()));
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());

        push(BotSubscriptionCommands.OPEN);
        assertThat(labels()).containsExactly("⏸ @older_chat", "📦 Архив", "➕ Добавить расписание", "🏠 Главное меню");
        click("➕ Добавить расписание");
        Message answer = reply("@channel_new", OWNER, REPLY_MESSAGE);
        answer.setMessageId(94321);
        assertThat(commands.handle(answer)).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 94321);
        click("Каждый день");
        click("09:00");
        click("◀️ Назад");
        click("10:00");
        click("00–09");
        click("10:05");
        click("🔗 Сохранять ссылки");
        assertThat(text).contains("10:05 МСК").doesNotContain("будет архивировано");

        click("❌ Отмена");
        click("⏸ @older_chat");
        click("🕒 Изменить расписание");
        click("◀️ Назад");
        assertThat(text).contains("Расписание на паузе");
        click("🔗 Изменить сохранение ссылок");
        click("◀️ Назад");
        click("🗑 Удалить");
        click("❌ Отмена");
        click("◀️ Назад");
        click("🏠 Главное меню");

        assertThat(labels()).containsExactly("📅 Расписание", "⚙️ Настройки",
                i18n.msg(BotLanguage.RU, "bot.button.feedback"));
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
        verify(subscriptions, never()).delete(anyLong());
    }

    @Test
    void aStatusChangeBetweenShowingAndClickingTheCardDoesNotRepeatTheOldAction() {
        when(subscriptions.scheduleAllowance(OWNER)).thenReturn(SubscriptionService.ScheduleAllowance.limited(1));
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(active));
        when(subscriptions.findOwned(OWNER, active.getId()))
                .thenReturn(Optional.of(active), Optional.of(saved(SubscriptionStatus.PAUSED)));
        when(chatRepository.findById(active.getChatRefId())).thenReturn(Optional.of(
                Chat.builder().chatIdRaw("@older_chat").build()));

        push(BotSubscriptionCommands.OPEN);
        assertThat(labels()).containsExactly("🟢 @older_chat", "📦 Архив", "🏠 Главное меню");
        click("🟢 @older_chat");
        click("⏸ На паузу");

        assertThat(labels()).contains("▶️ Возобновить").doesNotContain("⏸ На паузу");
        verify(subscriptions, never()).pause(anyLong());
    }

    @Test
    void retryingAChannelRequiresTheRightReplyAndAnExportableTarget() {
        when(messenger.getChatInfo("@private_chat")).thenReturn(
                ChatFullInfo.builder().id(-100L).type("private").build());
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());

        assertThat(commands.handle(message("/subscribe", OWNER))).isTrue();
        assertThat(commands.handle(reply("@ordinary_export", OWNER + 1, REPLY_MESSAGE))).isFalse();
        assertThat(commands.handle(reply("@ordinary_export", OWNER, REPLY_MESSAGE - 1))).isFalse();
        assertThat(commands.handle(reply("@private_chat", OWNER, REPLY_MESSAGE))).isTrue();
        assertThat(text).contains("Не удалось распознать публичный чат");
        assertThat(commands.handle(reply("@correct_chat", OWNER, REPLY_MESSAGE))).isTrue();
        click("Раз в неделю");
        click("23:00");
        click("50–59");
        click("23:59");
        click("📄 Без ссылок");
        assertThat(text).contains("23:59 МСК", "без ссылок");
    }

    @Test
    void onlyCurrentSubscriptionButtonsCanBeRoutedFromATelegramUpdate() {
        assertThat(commands.handle(new Message())).isFalse();
        Message noSender = message("a message", OWNER);
        noSender.setFrom(null);
        assertThat(commands.handle(noSender)).isFalse();

        assertThat(commands.handleCallback(callback(null))).isFalse();
        assertThat(commands.handleCallback(callback("settings:open"))).isFalse();
        CallbackQuery noMessage = callback(BotSubscriptionCommands.OPEN);
        noMessage.setMessage(null);
        assertThat(commands.handleCallback(noMessage)).isTrue();
        CallbackQuery noSenderCallback = callback(BotSubscriptionCommands.OPEN);
        noSenderCallback.setFrom(null);
        assertThat(commands.handleCallback(noSenderCallback)).isTrue();

        push("subs:1:delete:yes");
        verify(messenger).editMessage(eq(OWNER), eq(MENU_MESSAGE),
                eq("Экран устарел. Откройте «Расписание» заново."), any(InlineKeyboardMarkup.class));
        verify(subscriptions, never()).delete(anyLong());
    }

    @Test
    void invalidLegacySchedulesLeaveTheSubscriptionUnchanged() {
        assertThat(commands.handle(message("/subscribe @channel_new 48", OWNER))).isTrue();
        assertThat(commands.handle(message("/subscribe @channel_new 25 09:00", OWNER))).isTrue();
        assertThat(commands.handle(message("/subscribe @channel_new 24 24:00", OWNER))).isTrue();
        verify(messenger, times(3)).send(OWNER, i18n.msg(BotLanguage.RU, "bot.subscription.manage_usage"));
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void legacyCreateBackShowsTheRightMinuteRange() {
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());

        assertThat(commands.handle(message("/subscribe @channel_new 48 09:47", OWNER))).isTrue();
        click("◀️ Назад");

        assertThat(labels()).contains("09:40", "09:47", "09:49").doesNotContain("09:07");
    }

    @Test
    void legacyEditBackShowsTheRightMinuteRange() {
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.findOwned(OWNER, active.getId())).thenReturn(Optional.of(active));

        assertThat(commands.handle(message("/subscriptions edit 3 48 09:47", OWNER))).isTrue();
        click("◀️ Назад");

        assertThat(labels()).contains("09:40", "09:47", "09:49").doesNotContain("09:07");
    }

    @Test
    void correctingALegacyCreateChannelKeepsTheSuppliedSchedule() {
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());

        assertThat(commands.handle(message("/subscribe invalid 48 09:47", OWNER))).isTrue();
        assertThat(commands.handle(reply("@channel_new", OWNER, REPLY_MESSAGE))).isTrue();
        click("🔗 Сохранять ссылки");

        assertThat(text).contains("09:47 МСК");
    }

    @Test
    void listsPausedAndActiveAndOffersAnotherSubscriptionBelowLimit() {
        var paused = saved(SubscriptionStatus.PAUSED);
        var active = com.tcleaner.dashboard.domain.ChatSubscription.builder()
                .id(4L).chatRefId(9L).botUserId(OWNER)
                .periodHours(24).desiredTimeMsk("10:00").status(SubscriptionStatus.ACTIVE).build();
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(paused, active));

        push(BotSubscriptionCommands.OPEN);

        assertThat(labels()).containsExactly("⏸ 8", "🟢 9", "📦 Архив", "➕ Добавить расписание", "🏠 Главное меню");
    }

    @Test
    void listPaginatesAndCountsOnlyActiveSchedules() {
        var rows = java.util.stream.IntStream.range(0, 12).mapToObj(i ->
                ChatSubscription.builder().id((long) i + 1).chatRefId((long) i + 100)
                        .botUserId(OWNER).periodHours(24).desiredTimeMsk("09:00")
                        .status(i == 0 ? SubscriptionStatus.ACTIVE : SubscriptionStatus.PAUSED).build()).toList();
        when(subscriptions.listForUser(OWNER)).thenReturn(rows);
        push(BotSubscriptionCommands.OPEN);
        assertThat(text).contains(i18n.msg(BotLanguage.RU, "bot.subui.usage", 1, 5));
        assertThat(labels()).contains("➕ Добавить расписание",
                i18n.msg(BotLanguage.RU, "bot.subui.next"));
        click(i18n.msg(BotLanguage.RU, "bot.subui.next"));
        assertThat(labels()).contains("⏸ 110", "⏸ 111", i18n.msg(BotLanguage.RU, "bot.subui.previous"))
                .doesNotContain("⏸ 109");
        click(i18n.msg(BotLanguage.RU, "bot.subui.previous"));
        assertThat(labels()).contains("⏸ 109");
    }

    @Test
    void fullLimitWithoutRecurringBillingHidesTheOffer() {
        when(subscriptions.scheduleAllowance(OWNER)).thenReturn(SubscriptionService.ScheduleAllowance.limited(1));
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(saved(SubscriptionStatus.ACTIVE)));
        push(BotSubscriptionCommands.OPEN);
        assertThat(markup.getKeyboard().stream().flatMap(List::stream))
                .noneMatch(button -> "ai:plans".equals(button.getCallbackData()));
    }

    @Test
    void fullLimitOffersPlansAndBlocksDirectCreation() {
        var passes = mock(RecapPasses.class);
        when(passes.recurringEnabled()).thenReturn(true);
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(commands, "keyboards"), "passes", passes);
        when(subscriptions.scheduleAllowance(OWNER)).thenReturn(SubscriptionService.ScheduleAllowance.limited(1));
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(saved(SubscriptionStatus.ACTIVE)));
        push(BotSubscriptionCommands.OPEN);
        assertThat(text).contains(i18n.msg(BotLanguage.RU, "bot.subui.usage", 1, 1));
        assertThat(labels()).doesNotContain("➕ Добавить расписание");
        var plan = markup.getKeyboard().stream().flatMap(List::stream)
                .filter(button -> "ai:plans".equals(button.getCallbackData())).findFirst();
        assertThat(plan).isPresent();
        assertThat(commands.handle(message("/subscribe @channel_new 24 09:00", OWNER))).isTrue();
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void archivedSubscriptionsAreHiddenAndCannotBeOpenedFromAnOlderList() {
        var archived = saved(SubscriptionStatus.ARCHIVED);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(archived), List.of(saved(SubscriptionStatus.ACTIVE)));
        when(subscriptions.findOwned(OWNER, archived.getId())).thenReturn(Optional.of(archived));

        push(BotSubscriptionCommands.OPEN);
        assertThat(text).contains("У вас пока нет выгрузок по расписанию.");
        push(BotSubscriptionCommands.OPEN);
        click("🟢 8");
        verify(messenger).send(OWNER, "Расписание не найдено.");
    }

    @Test
    void emptyArchiveReturnsToSchedules() {
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of());
        push(BotSubscriptionCommands.OPEN);
        click("📦 Архив");
        assertThat(text).contains("Архив расписаний пуст.");
        click("◀️ Назад");
        assertThat(labels()).contains("📦 Архив");
    }

    @Test
    void archiveIsAvailableWhenEmptyAndPaginates() {
        var archived = java.util.stream.IntStream.range(0, 12).mapToObj(i ->
                ChatSubscription.builder().id((long) i + 1).chatRefId((long) i + 100)
                        .botUserId(OWNER).periodHours(24).desiredTimeMsk("09:00")
                        .status(SubscriptionStatus.ARCHIVED).version(1L).build()).toList();
        when(subscriptions.listForUser(OWNER)).thenReturn(archived);
        push(BotSubscriptionCommands.OPEN);
        assertThat(labels()).contains("📦 Архив").doesNotContain("📦 100 · 09:00");
        click("📦 Архив");
        assertThat(labels()).contains("📦 100 · 09:00", "📦 109 · 09:00", "Далее →");
        click("Далее →");
        assertThat(labels()).contains("📦 110 · 09:00", "📦 111 · 09:00", "← Назад")
                .doesNotContain("📦 109 · 09:00");
    }

    @Test
    void restoringUsesTheVersionShownOnTheArchivedCard() {
        var archived = ChatSubscription.builder().id(3L).chatRefId(8L).botUserId(OWNER)
                .periodHours(24).desiredTimeMsk("09:00").status(SubscriptionStatus.ARCHIVED).version(7L).build();
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(archived));
        when(subscriptions.findOwned(OWNER, 3L)).thenReturn(Optional.of(archived));
        when(subscriptions.restore(3L, OWNER, 7L)).thenReturn(active);
        push(BotSubscriptionCommands.OPEN);
        click("📦 Архив");
        click("📦 8 · 09:00");
        archived.setVersion(8L);
        click("▶️ Возобновить");
        verify(subscriptions).restore(3L, OWNER, 7L);
        assertThat(text).contains("Расписание активно");
    }

    @Test
    void staleArchivedCardReportsConflict() {
        var archived = ChatSubscription.builder().id(3L).chatRefId(8L).botUserId(OWNER)
                .periodHours(24).desiredTimeMsk("09:00").status(SubscriptionStatus.ARCHIVED).version(7L).build();
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(archived));
        when(subscriptions.findOwned(OWNER, 3L)).thenReturn(Optional.of(archived));
        when(subscriptions.restore(3L, OWNER, 7L)).thenThrow(new IllegalStateException());
        push(BotSubscriptionCommands.OPEN);
        click("📦 Архив");
        click("📦 8 · 09:00");
        click("▶️ Возобновить");
        verify(messenger).send(OWNER, i18n.msg(BotLanguage.RU, "bot.subui.conflict"));
    }

    @Test
    void expiredChannelPromptsAndTheirButtonsCanNoLongerChangeTheDraft() {
        assertThat(commands.handle(message("/subscribe", OWNER))).isTrue();
        String cancelData = markup.getKeyboard().getFirst().getLast().getCallbackData();
        Map<?, ?> flows = (Map<?, ?>) ReflectionTestUtils.getField(commands, "flows");
        ReflectionTestUtils.setField(flows.get(OWNER), "updatedAt", Instant.now().minusSeconds(10_800));

        assertThat(commands.handle(reply("@channel_new", OWNER, REPLY_MESSAGE))).isFalse();
        push(cancelData);
        verify(messenger).editMessage(eq(OWNER), eq(MENU_MESSAGE),
                eq("Экран устарел. Откройте «Расписание» заново."), any(InlineKeyboardMarkup.class));
    }

    @Test
    void unknownAndIncompleteManagementCommandsCannotChangeASubscription() {
        when(subscriptions.findOwned(OWNER, 3L)).thenReturn(Optional.of(saved(SubscriptionStatus.ACTIVE)));
        for (String action : List.of("delete", "edit 3 48", "remove 3", "pause 3 extra")) {
            assertThat(commands.handle(message("/subscriptions " + action, OWNER))).isTrue();
        }
        verify(messenger, times(4)).send(OWNER, i18n.msg(BotLanguage.RU, "bot.subscription.manage_usage"));
        verify(subscriptions, times(1)).findOwned(OWNER, 3L);
        verify(subscriptions, never()).delete(anyLong());
        verify(subscriptions, never()).pause(anyLong());
    }

    @Test
    void failedManagementActionsShowLocalisedRecoveryInstructionsWithoutDatabaseDetails() {
        when(subscriptions.findOwned(OWNER, 3L))
                .thenThrow(new java.time.format.DateTimeParseException("invalid", "25:61", 0))
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("concurrent update"))
                .thenThrow(new IllegalStateException("private database detail"));
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(commands.handle(message("/subscriptions pause 3", OWNER))).isTrue();
        }
        verify(messenger).send(OWNER, i18n.msg(BotLanguage.RU, "bot.subscription.manage_usage"));
        verify(messenger, times(2)).send(OWNER, i18n.msg(BotLanguage.RU, "bot.subui.conflict"));
        verify(subscriptions, never()).pause(anyLong());
    }

    @Test
    void ordinaryMessagesAndExpiredRepliesCannotSupplyAChannelAfterCleanup() {
        assertThat(commands.handle(message("/subscribe", OWNER))).isTrue();
        assertThat(commands.handle(message("@unrelated_chat", OWNER))).isFalse();
        commands.evictExpiredFlows();
        Map<?, ?> flows = (Map<?, ?>) ReflectionTestUtils.getField(commands, "flows");
        ReflectionTestUtils.setField(flows.get(OWNER), "updatedAt", Instant.now().minusSeconds(10_800));
        commands.evictExpiredFlows();
        assertThat(flows).isEmpty();
        assertThat(commands.handle(reply("@channel_new", OWNER, REPLY_MESSAGE))).isFalse();
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void reviewDoesNotClaimAnActiveSubscriptionWillBeArchived() {
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(), List.of(saved(SubscriptionStatus.ACTIVE)));
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());
        assertThat(commands.handle(message("/subscribe @channel_new 48 09:47", OWNER))).isTrue();
        click("🔗 Сохранять ссылки");
        assertThat(text).contains("@channel_new").doesNotContain(i18n.msg(BotLanguage.RU, "bot.subui.paused_replace"));
        verify(subscriptions, never()).delete(anyLong());
    }

    private List<String> labels() {
        return markup.getKeyboard().stream().flatMap(List::stream).map(InlineKeyboardButton::getText).toList();
    }

    private void click(String label) {
        String data = markup.getKeyboard().stream().flatMap(List::stream)
                .filter(key -> label.equals(key.getText())).findFirst().orElseThrow().getCallbackData();
        push(data);
    }

    private void push(String data) {
        assertThat(commands.handleCallback(callback(data))).isTrue();
    }

    private CallbackQuery callback(String data) {
        CallbackQuery callback = new CallbackQuery();
        callback.setId("test");
        callback.setFrom(owner);
        callback.setData(data);
        callback.setMessage(message(null, OWNER));
        return callback;
    }

    private Message reply(String value, long chatId, int replyId) {
        Message message = message(value, chatId);
        Message previous = new Message();
        previous.setMessageId(replyId);
        message.setReplyToMessage(previous);
        return message;
    }

    private Message message(String value, long chatId) {
        Message message = new Message();
        message.setMessageId(MENU_MESSAGE);
        message.setText(value);
        message.setFrom(owner);
        message.setChat(org.telegram.telegrambots.meta.api.objects.chat.Chat.builder().id(chatId).type("private").build());
        return message;
    }

    private static ChatSubscription saved(SubscriptionStatus status) {
        return ChatSubscription.builder().id(3L).chatRefId(8L).botUserId(OWNER)
                .periodHours(24).desiredTimeMsk("09:00").status(status).build();
    }

    @Test
    void malformedTopicNeverCreatesAChannelWideSubscription() {
        assertThat(commands.handle(message("/subscribe", OWNER))).isTrue();
        assertThat(commands.handle(reply("https://t.me/channel_new/2147483648", OWNER, REPLY_MESSAGE))).isTrue();
        verify(chats, never()).upsert(anyString(), anyString(), any(), any(), any());
        verify(messenger, times(2)).askSensitiveReply(anyLong(), anyString());
    }

    @Test
    void pastedTopicMessageKeepsTheTopicButNotTheSurroundingPrivateNote() {
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).topicId(371).build());
        assertThat(commands.handle(message("/subscribe", OWNER))).isTrue();
        assertThat(commands.handle(reply("note-A https://t.me/channel_new/371/998?single end",
                OWNER, REPLY_MESSAGE))).isTrue();
        var raw = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(chats).upsert(org.mockito.ArgumentMatchers.eq("channel_new"), raw.capture(),
                org.mockito.ArgumentMatchers.eq(371), any(), any());
        assertThat(raw.getValue()).contains("channel_new").doesNotContain("note-A", "998", "single", "end");
    }

    @Test
    void anotherSubscriberNeverReceivesLegacyPrivateNotesFromTheSharedChat() {
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(active));
        when(subscriptions.findOwned(OWNER, active.getId())).thenReturn(Optional.of(active));
        when(chatRepository.findById(active.getChatRefId())).thenReturn(Optional.of(Chat.builder()
                .canonicalChatId("channel_new").chatIdRaw("note-A https://t.me/channel_new/371")
                .topicId(371).build()));
        push(BotSubscriptionCommands.OPEN);
        assertThat(labels()).contains("🟢 @channel_new/371");
        click("🟢 @channel_new/371");
        assertThat(text).contains("@channel_new/371").doesNotContain("note-A");
    }

    @Test
    void creatingWithAPausedSubscriptionDoesNotReplaceIt() {
        var paused = saved(SubscriptionStatus.PAUSED);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(paused));
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());
        when(subscriptions.createReviewed(OWNER, 90L, 24, "09:00", false, null))
                .thenReturn(saved(SubscriptionStatus.ACTIVE));

        assertThat(commands.handle(message("/subscribe @channel_new 24 09:00", OWNER))).isTrue();
        click("📄 Без ссылок");
        assertThat(text).doesNotContain("будет архивировано");
        click("✅ Добавить расписание");
        verify(subscriptions).createReviewed(OWNER, 90L, 24, "09:00", false, null);
    }

    @Test
    void scheduleOptInReviewsThePromptAndAllowsReturningToFileOnly() {
        var vault = mock(com.tcleaner.ai.AiVault.class);
        when(vault.enabled()).thenReturn(true);
        ReflectionTestUtils.setField(commands, "vault", vault);
        when(chats.upsert(anyString(), anyString(), any(), any(), any()))
                .thenReturn(Chat.builder().id(90L).build());
        commands.handle(message("/subscribe @channel_new 48 09:47", OWNER));
        click("🔗 Сохранять ссылки");
        click("✨ Автопересказ");
        click("Свой запрос");
        assertThat(commands.handle(reply("Только решения", OWNER, REPLY_MESSAGE))).isTrue();
        click("Как в настройках");
        assertThat(text).contains("Только решения", "12 токенов");
        click("✨ Автопересказ");
        click("✨ Кратко");
        click("◀️ Назад");
        click("◀️ Назад");
        assertThat(text).contains("Только решения");
        click("✨ Автопересказ");
        click("Только файл");
        assertThat(text).doesNotContain("Только решения", "12 токенов");
        verify(subscriptions, never()).createReviewed(anyLong(), anyLong(), anyInt(), anyString(), anyBoolean(), any());
    }

    @Test
    void createsRecapWithNamedConnectionAndTurnsItOffFromTheExistingCard() {
        var vault = mock(com.tcleaner.ai.AiVault.class);
        var providers = mock(com.tcleaner.ai.AiProviders.class);
        var provider = mock(com.tcleaner.ai.AiProviders.Adapter.class);
        var recaps = mock(ScheduledRecaps.class);
        var credential = new com.tcleaner.ai.AiVault.Credential("openai", "revision", true);
        String id = "40b76510-0000-4000-8000-000000000033";
        var profile = new com.tcleaner.ai.AiVault.Profile(credential, "model", 1024, 100);
        when(vault.enabled()).thenReturn(true);
        when(vault.connections(OWNER)).thenReturn(List.of(new com.tcleaner.ai.AiVault.Connection(id, "Work", credential)));
        when(vault.profiles(OWNER)).thenReturn(List.of(profile));
        when(providers.get("openai")).thenReturn(provider);
        when(provider.label()).thenReturn("OpenAI");
        ReflectionTestUtils.setField(commands, "vault", vault);
        ReflectionTestUtils.setField(commands, "providers", providers);
        ReflectionTestUtils.setField(commands, "recaps", recaps);
        when(chats.upsert(anyString(), anyString(), any(), any(), any())).thenReturn(Chat.builder().id(90L).build());
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.findOwned(OWNER, active.getId())).thenReturn(Optional.of(active));
        when(recaps.create(OWNER, 90L, 24, "09:00", false, null, id, null)).thenReturn(active);
        when(recaps.settings(OWNER, active.getId())).thenReturn(
                Optional.of(new ScheduledRecaps.Settings("version", id, false)), Optional.empty());
        commands.handle(message("/subscribe @channel_new 24 09:00", OWNER));
        click("📄 Без ссылок");
        click("✨ Автопересказ");
        click("✨ Кратко");
        click("OpenAI · Work · model");
        assertThat(text).contains("OpenAI · Work · model");
        click("✅ Добавить расписание");
        verify(recaps).create(OWNER, 90L, 24, "09:00", false, null, id, null);
        assertThat(text).contains("OpenAI · Work · model");
        click("✨ Автопересказ");
        click("Только файл");
        verify(recaps).disable(OWNER, active.getId(), "version");
        assertThat(text).doesNotContain("OpenAI · Work · model");
    }

    @Test
    void existingScheduleRejectsOversizedPromptAndSavesTheNextReply() {
        var vault = mock(com.tcleaner.ai.AiVault.class);
        var recaps = mock(ScheduledRecaps.class);
        when(vault.enabled()).thenReturn(true);
        when(vault.hasPersonalDefault(OWNER)).thenReturn(true);
        ReflectionTestUtils.setField(commands, "vault", vault);
        ReflectionTestUtils.setField(commands, "recaps", recaps);
        var active = saved(SubscriptionStatus.ACTIVE);
        when(subscriptions.listForUser(OWNER)).thenReturn(List.of(active));
        when(subscriptions.findOwned(OWNER, active.getId())).thenReturn(Optional.of(active));
        when(recaps.save(OWNER, active.getId(), null, null, "Решения")).thenReturn(active);
        when(recaps.settings(OWNER, active.getId())).thenReturn(Optional.empty(),
                Optional.of(new ScheduledRecaps.Settings("version", null, true)));
        when(messenger.deleteSensitiveMessage(eq(OWNER), anyInt())).thenReturn(true);
        push(BotSubscriptionCommands.OPEN);
        click(labels().stream().filter(label -> label.startsWith("🟢")).findFirst().orElseThrow());
        click("✨ Автопересказ");
        click("Свой запрос");
        assertThat(commands.handle(reply("x".repeat(2001), OWNER, REPLY_MESSAGE))).isTrue();
        verify(messenger, times(2)).askSensitiveReply(eq(OWNER), anyString());
        assertThat(commands.handle(reply("Решения", OWNER, REPLY_MESSAGE))).isTrue();
        click("Как в настройках");
        assertThat(text).contains("Решения", "Ключ или модель больше не работают");
        click("✅ Сохранить расписание");
        verify(recaps).save(OWNER, active.getId(), null, null, "Решения");
        assertThat(text).contains("Свой запрос").doesNotContain("Решения");
    }
}
