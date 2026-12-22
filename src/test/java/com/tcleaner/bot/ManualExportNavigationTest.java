package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.FeedbackService;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManualExportNavigationTest {
    private static final long OWNER = 42L;
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());
    private final BotKeyboards keyboards = new BotKeyboards(i18n);
    private final ExportJobProducer producer = mock(ExportJobProducer.class);
    private final BotUserUpserter users = mock(BotUserUpserter.class);
    private final BotMessenger messenger = mock(BotMessenger.class);
    private final BotSessionRegistry sessions = new BotSessionRegistry();
    private final ExportBotCommandHandler commands = new ExportBotCommandHandler(producer, messenger, i18n,
            keyboards, sessions, users, new QueueDisplayBuilder(i18n));
    private final ExportBotCallbackHandler callbacks = new ExportBotCallbackHandler(producer, messenger, i18n,
            keyboards, sessions, users, mock(SubscriptionService.class), commands, mock(FeedbackService.class));
    private InlineKeyboardMarkup screen;
    private String text;
    private BotLanguage language;

    @Test
    void supportFailureDoesNotLeaveAnInputPending() {
        when(messenger.editMessage(eq(OWNER), eq(7), anyString(), any())).thenReturn(null);
        assertThat(commands.promptSupport(OWNER, OWNER, 7, BotKeyboards.SETTINGS_BACK)).isZero();
        assertThat(sessions.get(OWNER).awaitingFeedback()).isFalse();
        verify(messenger).send(OWNER, i18n.msg(language, "bot.feedback.failed"));
        when(messenger.sendWithKeyboard(eq(OWNER), anyString(), any())).thenReturn(0);
        assertThat(commands.promptSupport(OWNER, OWNER, 0, BotKeyboards.SETTINGS_BACK)).isZero();
        assertThat(commands.handleFeedbackReply(OWNER, null, "ignored")).isFalse();
    }

    @Test
    void cancellingSupportKeepsMenuButCancellingSeparatePromptDeletesIt() {
        when(messenger.editMessage(eq(OWNER), eq(7), anyString(), any())).thenReturn(7);
        assertThat(commands.promptSupport(OWNER, OWNER, 7, BotKeyboards.SETTINGS_BACK)).isEqualTo(7);
        commands.cancelPendingSupport(OWNER);
        assertThat(sessions.get(OWNER).awaitingFeedback()).isFalse();
        verify(messenger, never()).deleteSensitiveMessage(OWNER, 7);
        sessions.get(OWNER).expectBilling(9, "billing:reply:51");
        commands.cancelPendingSupport(OWNER);
        verify(messenger).deleteSensitiveMessage(OWNER, 9);
    }

    @Test
    void billingReplyRequiresMatchingReplyAndRejectsInvalidText() {
        sessions.get(OWNER).expectBilling(9, "billing:reply:51");
        assertThat(commands.handleFeedbackReply(OWNER, null, "plain")).isFalse();
        assertThat(commands.handleFeedbackReply(OWNER, 8, "wrong")).isFalse();
        assertThat(commands.handleFeedbackReply(OWNER, 9, "/start")).isFalse();
        assertThat(commands.handleFeedbackReply(OWNER, 9, " ")).isTrue();
        assertThat(commands.handleFeedbackReply(OWNER, 9, "x".repeat(2001))).isTrue();
        assertThat(sessions.get(OWNER).awaitingFeedback()).isTrue();
        verify(messenger, org.mockito.Mockito.times(2)).send(OWNER, i18n.msg(language, "bot.ai.payment_prompt"));
    }

    @Test
    void billingPromptHandlesMissingTopicPanelAndTelegramFailure() {
        var feedback = mock(FeedbackService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(commands, "feedback", feedback);
        assertThat(commands.promptBilling(OWNER, "unknown", 7)).isFalse();
        when(feedback.billingTopic(OWNER, "billing:refund")).thenReturn("refund_button");
        when(feedback.billingTopic(OWNER, "billing:reply:51")).thenReturn("reply_button");
        assertThat(commands.promptBilling(OWNER, "billing:refund", 7)).isTrue();
        verify(messenger).send(OWNER, i18n.msg(language, "bot.feedback.failed"));
        assertThat(commands.promptBilling(OWNER, "billing:reply:51", 7)).isTrue();
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(9);
        assertThat(commands.promptBilling(OWNER, "billing:refund", 0)).isTrue();
        assertThat(sessions.get(OWNER).billingAction()).isEqualTo("billing:refund");
        assertThat(commands.handleFeedbackReply(OWNER, 9, " ")).isTrue();
        verify(messenger).send(OWNER, i18n.msg(language, "bot.feedback.reply"));
    }

    @BeforeEach
    void captureScreens() {
        language = BotLanguage.EN;
        when(users.resolveLanguage(OWNER)).thenAnswer(call -> language);
        when(users.getLanguage(OWNER)).thenAnswer(call -> Optional.of(language.getCode()));
        doAnswer(call -> {
            text = call.getArgument(1);
            screen = call.getArgument(2);
            return null;
        }).when(messenger).sendWithKeyboard(eq(OWNER), anyString(), any());
        doAnswer(call -> {
            text = call.getArgument(2);
            screen = call.getArgument(3);
            return null;
        }).when(messenger).editMessage(eq(OWNER), eq(7), anyString(), any());
        doAnswer(call -> {
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(messenger).withTaskMessageLock(anyString(), any());
    }

    private void enter(String input) {
        commands.handleMessageText(OWNER, OWNER, input, BotWorkAdmission.IMMEDIATE);
    }

    private void click(String key) {
        String label = i18n.msg(language, key);
        assertThat(label).isNotEqualTo(key);
        press(screen.getKeyboard().stream().flatMap(List::stream)
                .filter(button -> button.getText().equals(label)).findFirst().orElseThrow().getCallbackData());
    }

    private void press(String data) {
        assertThat(data.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(64);
        callbacks.handleCallbackSafe(callback(data));
    }

    private CallbackQuery callback(String data) {
        var callback = new CallbackQuery();
        callback.setId("fixture");
        callback.setData(data);
        callback.setFrom(User.builder().id(OWNER).firstName("Test").isBot(false).build());
        var message = new Message();
        message.setMessageId(7);
        message.setChat(Chat.builder().id(OWNER).type("private").build());
        callback.setMessage(message);
        return callback;
    }

    @Test
    void lockedRangesOfferPlansAndReturnToTheSameChatAndFreePreset() {
        when(producer.historyLocked(OWNER)).thenReturn(true);
        when(producer.requiresPremium(OWNER, null)).thenReturn(true);
        when(producer.requiresPremium(OWNER, "2020-01-01T00:00:00")).thenReturn(true);
        var passes = mock(RecapPasses.class);
        when(passes.recurringEnabled()).thenReturn(true);
        when(passes.recurringSalesOpen()).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(keyboards, "passes", passes);
        when(messenger.editMessage(eq(OWNER), eq(7), anyString(), any())).thenAnswer(call -> {
            text = call.getArgument(2);
            screen = call.getArgument(3);
            return 7;
        });
        press(BotKeyboards.NEW_EXPORT);
        enter("@channel_a");
        var all = screen.getKeyboard().getFirst().getFirst();
        assertThat(all.getText()).startsWith("🔒");
        press(all.getCallbackData());
        verify(passes).recurringSalesOpen();
        assertThat(text).contains("7", ExportAccess.firstFreeDate().format(BotInputParser.dateFormat()));
        assertThat(screen.getKeyboard().getFirst().getFirst().getCallbackData()).isEqualTo("ai:plans");
        click("bot.button.back");
        assertThat(text).contains("@channel_a");
        click("bot.button.date_range");
        var start = screen.getKeyboard().getFirst().getFirst();
        assertThat(start.getText()).startsWith("🔒");
        press(start.getCallbackData());
        assertThat(text).startsWith("🔒");
        click("bot.button.back");
        click("bot.button.date_range");
        enter("01.01.2020");
        assertThat(text).startsWith("🔒");
        verify(producer).getActiveExport(OWNER); // Only the initial target check.
        click("bot.button.last_7d");
        verify(producer).enqueue(eq(OWNER), eq(OWNER), anyString(), isNull(),
                eq(ExportAccess.firstFreeDate() + "T00:00:00"), anyString(), isNull(), isNull(), anyString(), eq("7d"));
        verify(messenger, never()).sendWithKeyboard(eq(OWNER), anyString(), any());
    }

    @Test
    void lostPremiumAtEnqueueOpensFreeChoiceWithoutCreatingARetry() {
        when(producer.enqueue(eq(OWNER), eq(OWNER), anyString(), isNull(), isNull(), isNull(), anyString()))
                .thenThrow(new ExportAccess.PremiumRequired());
        enter("@channel_a");
        click("bot.button.export_all");
        assertThat(text).startsWith("🔒");
        assertThat(screen.getKeyboard().getFirst().getFirst().getCallbackData()).isEqualTo("billing:support");
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
    }

    @Test
    void callbackWithoutPayloadIsAcknowledgedWithoutChangingTheDraft() {
        enter("@channel_a");
        var original = screen;
        callbacks.handleCallbackSafe(callback(null));
        verify(messenger).answerCallback("fixture");
        assertThat(screen).isSameAs(original);
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
    }

    @Test
    void replyingWithACommandDoesNotConsumeTheFeedbackPrompt() {
        var session = sessions.get(OWNER);
        session.expectFeedback(312);
        assertThat(commands.handleFeedbackReply(OWNER, 312, "/settings")).isFalse();
        assertThat(session.isFeedbackReply(312)).isTrue();
    }

    @Test
    void supportAcceptsNextPlainMessageWithoutReply() {
        var feedback = mock(FeedbackService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(commands, "feedback", feedback);
        when(feedback.submit(OWNER, "Please refund my payment")).thenReturn(FeedbackService.Result.SENT);
        var session = sessions.get(OWNER);
        session.expectFeedback(312);
        assertThat(commands.handleFeedbackReply(OWNER, null, "Please refund my payment")).isTrue();
        assertThat(session.isFeedbackReply(312)).isFalse();
    }

    @Test
    void unrelatedReplyDoesNotSubmitSupport() {
        var session = sessions.get(OWNER);
        session.expectFeedback(312);
        assertThat(commands.handleFeedbackReply(OWNER, 999, "unrelated reply")).isFalse();
        assertThat(session.isFeedbackReply(312)).isTrue();
    }

    @Test
    void navigationCancelsSupportWithoutSendingText() {
        var session = sessions.get(OWNER);
        session.expectFeedback(312);
        commands.cancelPendingSupport(OWNER);
        assertThat(commands.handleFeedbackReply(OWNER, null, "next message")).isFalse();
        assertThat(session.isFeedbackReply(312)).isFalse();
    }

    @Test
    void supportPromptIsScopedToItsOwner() {
        sessions.get(OWNER).expectFeedback(312);
        assertThat(commands.handleFeedbackReply(OWNER + 1, null, "another user")).isFalse();
        assertThat(sessions.get(OWNER).isFeedbackReply(312)).isTrue();
    }

    @Test
    void cancelStillAnswersWhenTheUserAlreadyDeletedTheProgressCard() {
        String task = "export_gone";
        var result = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false);
        when(producer.getQueueMessageRef(task)).thenReturn(new ExportJobProducer.QueueMessageRef(OWNER, 7));
        when(producer.isJobCancelled(task)).thenReturn(true);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(eq(OWNER), eq(7), anyString()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        commands.notifyExportCancellation(OWNER, new ExportBotCommandHandler.ExportCancellation(task, result), false);
        verify(messenger).sendGetId(OWNER, i18n.msg(language, "bot.cancel.ok", task));
    }

    @Test
    void cancellationUsesNewCardForLaterConfirmationButDoesNotDuplicateAnUncertainEdit() {
        var old = new ExportJobProducer.QueueMessageRef(OWNER, 7);
        var result = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false);
        String task = "export_gone_after_request";
        var request = new ExportBotCommandHandler.ExportCancellation(task, result);
        String requested = i18n.msg(language, "bot.cancel.requested", task);
        when(producer.getQueueMessageRef(task)).thenReturn(old);
        when(messenger.tryEditMessageWithoutKeyboardWithOutcome(OWNER, 7, requested))
                .thenReturn(BotMessenger.EditOutcome.RETRYABLE_FAILURE, BotMessenger.EditOutcome.PERMANENT_FAILURE);
        when(messenger.sendGetId(OWNER, requested)).thenReturn(17);
        commands.notifyExportCancellation(OWNER, request, false);
        verify(messenger, never()).sendGetId(eq(OWNER), anyString());
        commands.notifyExportCancellation(OWNER, request, false);
        verify(messenger).sendGetId(OWNER, requested);
        verify(producer).replaceRejectedQueueMessage(task, old, 17);
    }

    @Test
    void cancellationFallbackCannotReplaceAQueueCardRegisteredDuringSend() {
        String task = "export_race";
        var registered = new ExportJobProducer.QueueMessageRef(OWNER, 7);
        when(producer.getQueueMessageRef(task)).thenReturn(null, registered);
        when(producer.isQueueMessageRefFinal(task)).thenReturn(true);
        when(messenger.sendGetId(eq(OWNER), anyString())).thenReturn(15);
        var result = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false);
        commands.notifyExportCancellation(OWNER, new ExportBotCommandHandler.ExportCancellation(task, result), false);
        verify(messenger).sendGetId(OWNER, i18n.msg(language, "bot.cancel.requested", task));
        verify(producer).isQueueMessageRefFinal(task);
        verify(producer, never()).storeQueueMsgId(eq(task), anyLong(), anyInt());
    }

    @Test
    void targetStepRejectsActionsFromOtherStepsEvenWithACurrentToken() {
        press(BotKeyboards.NEW_EXPORT);
        var session = sessions.get(OWNER);
        press(session.bind(BotKeyboards.KEEP_TARGET));
        assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_TARGET);
        for (String action : List.of(BotKeyboards.CHANGE_TARGET, BotKeyboards.RETRY_EXPORT, BotKeyboards.KEEP_FROM)) {
            text = null;
            press(session.bind(action));
            assertThat(text).isEqualTo(i18n.msg(language, "bot.prompt.target"));
            assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_TARGET);
        }
        verify(messenger, never()).sendWithKeyboard(eq(OWNER), anyString(), any());
        verify(producer, never()).enqueue(anyLong(), anyLong(), any(), any(), any(), any(), anyString());
    }

    @Test
    void incompleteDateDraftFallsBackToAUsableMenuWithoutATarget() {
        var session = sessions.get(OWNER);
        session.setState(UserSession.State.AWAITING_TO_DATE);
        press(ExportBot.CB_TO_TODAY + ":expired");
        assertThat(text).isEqualTo(i18n.msg(language, "bot.start.help"));
        enter("@channel_a");
        assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
        assertThat(text).contains("@channel_a");
        verify(producer, never()).enqueue(anyLong(), anyLong(), any(), any(), any(), any(), anyString());
    }

    @Test
    void missingStartCannotBeReusedAndStaleChoicePreservesAnExplicitOpenStart() {
        enter("@channel_a");
        var session = sessions.get(OWNER);
        String old = session.bind(ExportBot.CB_EXPORT_ALL);
        text = null;
        press(session.bind(BotKeyboards.KEEP_TARGET));
        assertThat(text).contains("@channel_a");
        click("bot.button.date_range");
        press(session.bind(BotKeyboards.KEEP_FROM));
        assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_FROM_DATE);
        click("bot.button.from_start");
        String expected = text;
        text = null;
        press(old);
        assertThat(text).isEqualTo(expected).contains(i18n.msg(language, "bot.prompt.from_start_line"));
        assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_TO_DATE);
        verify(producer, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void everyLocaleOffersAnExportEntryAndAnExitFromEveryDateStep(BotLanguage lang) {
        language = lang;
        enter("/start");
        assertThat(screen.getKeyboard().stream().flatMap(List::stream))
                .noneMatch(button -> BotKeyboards.NEW_EXPORT.equals(button.getCallbackData()));
        assertThat(text).hasSizeLessThan(230);
        assertThat(text).isEqualTo(i18n.msg(lang, "bot.start.help"));
        enter("https://t.me/channel_a/371");
        click("bot.button.date_range");
        click("bot.button.from_start");
        click("bot.button.main_menu");
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.IDLE);
        assertThat(text).isEqualTo(i18n.msg(lang, "bot.start.help"));
        click("bot.settings.title");
        click("bot.settings.change_language");
        click("bot.button.back");
        assertThat(text).isEqualTo(i18n.msg(lang, "bot.settings.title"));
    }

    @Test
    void targetCorrectionsReuseTheSamePanelAndBackKeepsThePreviousTargetAvailable() {
        press(BotKeyboards.NEW_EXPORT);
        enter("https://t.me/+private");
        assertThat(text).contains(i18n.msg(language, "bot.error.private_chat_forbidden"));
        enter("https://t.me/channel_a/371");
        click("bot.button.back");
        assertThat(screen.getKeyboard().stream().flatMap(List::stream).map(button -> button.getText()))
                .contains("@channel_a/371");
        press(screen.getKeyboard().stream().flatMap(List::stream)
                .filter(button -> button.getText().equals("@channel_a/371")).findFirst().orElseThrow().getCallbackData());
        assertThat(text).contains("@channel_a/371");
        verify(messenger, never()).sendWithKeyboard(eq(OWNER), anyString(), any());
        verify(producer, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @Test
    void typedChatAndDatesStayOnTheOpenedExportCardThroughAcceptance() {
        when(producer.enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), isNull(),
                eq("2025-03-01T00:00:00"), eq("2025-03-05T23:59:59"), anyString())).thenReturn("accepted");
        when(messenger.tryEditMessageWithOutcome(eq(OWNER), eq(7), contains("accepted"), any()))
                .thenReturn(BotMessenger.EditOutcome.UPDATED);
        when(producer.getQueueMessageRef("accepted"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(OWNER, 9));
        press(BotKeyboards.NEW_EXPORT);
        enter("@channel_a");
        click("bot.button.date_range");
        enter("31.02.2025");
        enter("01.03.2025");
        enter("28.02.2025");
        enter("05.03.2025");

        verify(messenger, never()).sendWithKeyboard(eq(OWNER), anyString(), any());
        verify(messenger, never()).sendWithKeyboardGetId(eq(OWNER), anyString(), any());
        verify(producer).storeQueueMsgId("accepted", OWNER, 7);
        verify(messenger).deleteSensitiveMessage(OWNER, 7);
    }

    @Test
    void staleActionReturnsToCurrentDraftWithoutApplyingTheOldChoice() {
        enter("@channel_a");
        String old = sessions.get(OWNER).bind(ExportBot.CB_EXPORT_ALL);
        enter("https://t.me/channel_b/371");
        click("bot.button.date_range");
        enter("01.03.2025");
        text = null;
        screen = null;
        press(old);
        assertThat(text).contains("@channel_b/371", "01.03.2025");
        verify(producer, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        click("bot.button.to_today");
        verify(producer).enqueue(eq(OWNER), eq(OWNER), eq("channel_b"), eq(371),
                eq("2025-03-01T00:00:00"), isNull(), anyString());
    }

    @Test
    void expiredActionWithoutDraftOffersMenuAndNeverOverwritesAStatusCard() {
        press(ExportBot.CB_EXPORT_ALL + ":expired");
        assertThat(screen).isNotNull();
        verify(messenger, never()).editMessage(eq(OWNER), eq(7), anyString(), any());
        enter("@channel_a");
        click("bot.button.main_menu");
        assertThat(text).isEqualTo(i18n.msg(language, "bot.start.help"));
        verify(producer, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @Test
    void reopeningAcceptedExportRestoresTopicAndDatesButRequiresAnExplicitNewSelection() {
        when(producer.enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), eq(371),
                eq("2025-03-01T00:00:00"), eq("2025-03-05T23:59:59"), anyString())).thenReturn("export_one");
        enter("https://t.me/channel_a/371");
        String old = sessions.get(OWNER).bind(ExportBot.CB_EXPORT_ALL);
        click("bot.button.date_range");
        enter("01.03.2025");
        enter("05.03.2025");
        text = null;
        press(old);
        assertThat(text).contains("@channel_a/371", "01.03.2025", "05.03.2025");
        String firstAction = sessions.get(OWNER).bind(ExportBot.CB_EXPORT_ALL);
        press("range_again:export_one");
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
        assertThat(firstAction).isNotEqualTo(old);
        verify(producer).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), eq(371), any(), any(), anyString());
    }

    @Test
    void goingBackOffersThePreviousStartWithoutTypingItAgain() {
        enter("@channel_a");
        click("bot.button.date_range");
        enter("01.03.2025");
        assertThat(text).contains("@channel_a", "01.03.2025");
        click("bot.button.back");
        press(screen.getKeyboard().stream().flatMap(List::stream)
                .filter(button -> button.getText().contains("01.03.2025")).findFirst().orElseThrow().getCallbackData());
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_TO_DATE);
        click("bot.button.to_today");
        verify(producer).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), isNull(),
                eq("2025-03-01T00:00:00"), isNull(), anyString());
    }

    @Test
    void cancellingFromTheReminderUpdatesTheRealTaskMessage() {
        when(producer.getActiveExport(OWNER)).thenReturn("export_active");
        when(producer.getQueueMessageRef("export_active"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(OWNER, 88));
        var accepted = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false);
        when(producer.requestCancelIfCurrent(OWNER, "export_active")).thenReturn(accepted);
        enter("@channel_a");
        click("bot.button.cancel_export");
        verify(producer).completeCancelRequest(OWNER, "export_active", accepted, false);
        verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(eq(OWNER), eq(88), contains("export_active"));
        verify(producer, never()).storeQueueMsgId(anyString(), anyLong(), anyInt());
    }

    @Test
    void todayCannotCompleteAnInvertedRange() {
        enter("@channel_a");
        click("bot.button.date_range");
        enter("01.03.9999");
        click("bot.button.to_today");
        assertThat(text).contains(i18n.msg(language, "bot.error.reversed_dates"));
        verify(producer, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        click("bot.button.back");
        enter("01.03.2025");
        click("bot.button.to_today");
        verify(producer).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), isNull(),
                eq("2025-03-01T00:00:00"), isNull(), anyString());
    }

    @Test
    void activeExportShortcutCannotCancelAnotherTaskOrReplaceTheQueueReference() {
        when(producer.getActiveExport(OWNER)).thenReturn("export_old");
        when(producer.requestCancelIfCurrent(OWNER, "export_old")).thenReturn(
                new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.NOT_ACTIVE, false));
        enter("@channel_a");
        click("bot.button.cancel_export");
        verify(producer).requestCancelIfCurrent(OWNER, "export_old");
        verify(producer, never()).storeQueueMsgId(anyString(), anyLong(), anyInt());
        verify(producer, never()).completeCancelRequest(anyLong(), anyString(), any(), anyBoolean());
    }

    @Test
    void failedRangeCardEditSendsTheCurrentButtonsWithTheirFreshToken() throws TelegramApiException {
        enter("@channel_a");
        var session = sessions.get(OWNER);
        String action = session.bind(ExportBot.CB_DATE_RANGE);
        var client = mock(TelegramClient.class);
        when(client.execute(any(EditMessageText.class))).thenThrow(new TelegramApiException("edit unavailable"));
        var replacement = new Message();
        replacement.setMessageId(82);
        when(client.execute(any(SendMessage.class))).thenReturn(replacement);
        var outbound = new BotMessenger(client, "synthetic");
        var handler = new ExportBotCallbackHandler(producer, outbound, i18n, keyboards, sessions, users,
                mock(SubscriptionService.class), commands, mock(FeedbackService.class));
        var callback = new CallbackQuery();
        callback.setId("fixture");
        callback.setData(action);
        callback.setFrom(User.builder().id(OWNER).firstName("Test").isBot(false).build());
        var message = new Message();
        message.setMessageId(7);
        message.setChat(Chat.builder().id(OWNER).type("private").build());
        callback.setMessage(message);
        handler.handleCallbackSafe(callback);

        verify(client).execute(any(EditMessageText.class));
        var sent = org.mockito.ArgumentCaptor.forClass(SendMessage.class);
        verify(client).execute(sent.capture());
        assertThat(sent.getValue().getChatId()).isEqualTo(Long.toString(OWNER));
        var keyboard = (InlineKeyboardMarkup) sent.getValue().getReplyMarkup();
        assertThat(keyboard.getKeyboard().stream().flatMap(List::stream).map(button -> button.getCallbackData()))
                .contains(session.bind(ExportBot.CB_FROM_START), session.bind(ExportBot.CB_BACK_TO_DATE_CHOICE));
        enter("01.03.2025");
        verify(messenger).editMessage(eq(OWNER), eq(82), contains("01.03.2025"), any());
    }

    @Test
    void unchangedNavigationAndFailedStatusEditsNeverDuplicateTheMessage() throws TelegramApiException {
        var client = mock(TelegramClient.class);
        when(client.execute(any(EditMessageText.class)))
                .thenThrow(new TelegramApiException("Bad Request: message is not modified"))
                .thenThrow(new TelegramApiException("status unavailable"));
        var outbound = new BotMessenger(client, "synthetic");
        outbound.editMessage(OWNER, 7, "Menu", keyboards.mainMenuKeyboard(language));
        outbound.editMessageWithoutKeyboard(OWNER, 8, "Finished");
        outbound.editMessage(OWNER, 9, "Finished", null);
        verify(client, never()).execute(any(SendMessage.class));
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void failedAdmissionOffersOneBoundRetryWithTheSameTopicAndDates(BotLanguage lang) {
        language = lang;
        when(producer.enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), eq(371),
                eq("2025-03-01T00:00:00"), eq("2025-03-05T23:59:59"), anyString()))
                .thenThrow(new ExportJobProducer.WorkerUnavailableException()).thenReturn("accepted");
        enter("https://t.me/channel_a/371");
        click("bot.button.date_range");
        enter("01.03.2025");
        enter("05.03.2025");
        assertThat(text).contains(i18n.msg(lang, "bot.error.export_unavailable"), "@channel_a/371",
                "01.03.2025", "05.03.2025");
        String retry = screen.getKeyboard().stream().flatMap(List::stream)
                .filter(b -> b.getText().equals(i18n.msg(lang, "bot.ai.retry")))
                .findFirst().orElseThrow().getCallbackData();
        press(retry);
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.IDLE);
        press(retry);
        verify(producer, org.mockito.Mockito.times(2)).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"),
                eq(371), eq("2025-03-01T00:00:00"), eq("2025-03-05T23:59:59"), anyString());
        assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
        assertThat(text).contains("@channel_a/371", "01.03.2025", "05.03.2025");
    }

    @Test
    void retryOfQuickPresetCannotBeUsedAgainstAnotherChat() {
        when(producer.enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), isNull(), anyString(), anyString(),
                isNull(), isNull(), anyString(), eq("7d"))).thenThrow(new RuntimeException("offline"));
        enter("@channel_a");
        click("bot.button.last_7d");
        assertThat(text).contains(i18n.msg(language, "bot.error.queue_fail"));
        click("bot.ai.retry");
        verify(producer, org.mockito.Mockito.times(2)).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"),
                isNull(), anyString(), anyString(), isNull(), isNull(), anyString(), eq("7d"));
        var retry = screen.getKeyboard().getFirst().getFirst().getCallbackData();
        click("bot.button.main_menu");
        enter("@channel_b");
        press(retry);
        verify(producer, never()).enqueue(anyLong(), anyLong(), eq("channel_b"), any(), any(), any(),
                any(), any(), any(), any());
    }

    @Test
    void badDateOffersImmediateCorrectionAndExitOnTheLatestMessage() {
        enter("@channel_a");
        click("bot.button.date_range");
        enter("31.02.2025");
        assertThat(text).contains(i18n.msg(language, "bot.error.invalid_date_format"));
        enter("01.03.2025");
        enter("31.04.2025");
        assertThat(text).contains("01.03.2025", i18n.msg(language, "bot.error.invalid_date_format"));
        click("bot.button.main_menu");
        assertThat(text).contains("https://t.me/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"t.me/channel_a/371/999", "t.me/channel_a/999?thread=371"})
    void publicLinksInTheShortFormShownInChatKeepTheirTopic(String link) {
        enter(link);
        assertThat(text).contains("@channel_a/371");
        click("bot.button.export_all");
        verify(producer).enqueue(eq(OWNER), eq(OWNER), eq("channel_a"), eq(371), isNull(), isNull(), anyString());
        for (String invalid : List.of("not.me/channel_a", "t.me/c/123/456", "t.me/+token",
                "t.me/channel_a/0", "t.me/channel_a/9999999999999")) {
            assertThat(new ChatEligibilityService().check(invalid).eligible()).isFalse();
        }
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void firstLaunchExplainsTheResultAndLetsUsersStartWithoutTypingACommand(BotLanguage lang) {
        language = lang;
        when(users.getLanguage(OWNER)).thenReturn(Optional.empty());
        enter("/start");
        var languages = screen.getKeyboard().stream().flatMap(List::stream).toList();
        assertThat(languages).hasSize(BotLanguage.allActive().size());
        press(languages.stream().filter(button -> button.getText().equals(lang.getDisplayName()))
                .findFirst().orElseThrow().getCallbackData());
        verify(users).setLanguage(OWNER, lang.getCode());
        assertThat(text).contains("TXT", "@telegram", "https://t.me/telegram")
                .doesNotContain("/123", "rlod_tg");
        when(users.getLanguage(OWNER)).thenReturn(Optional.of(lang.getCode()));
        enter("@channel_a");
        assertThat(text).contains("@channel_a");
    }
}
