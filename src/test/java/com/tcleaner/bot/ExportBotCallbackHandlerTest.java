package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ExportBotCallbackHandler")
class ExportBotCallbackHandlerTest {

    private ExportJobProducer jobProducerMock;
    private BotMessenger messengerMock;
    private BotUserUpserter userUpserterMock;
    private SubscriptionService subscriptionServiceMock;
    private ExportBotCallbackHandler handler;
    private com.tcleaner.dashboard.service.FeedbackService feedbackServiceMock;
    private BotSessionRegistry sessionRegistry;
    private ExportBotCommandHandler cmdHandler;

    @BeforeEach
    void setUp() {
        jobProducerMock = mock(ExportJobProducer.class);
        messengerMock = mock(BotMessenger.class);
        doAnswer(invocation -> {
            invocation.getArgument(1, Runnable.class).run();
            return null;
        }).when(messengerMock).withTaskMessageLock(anyString(), any(Runnable.class));
        userUpserterMock = mock(BotUserUpserter.class);
        subscriptionServiceMock = mock(SubscriptionService.class);
        when(userUpserterMock.resolveLanguage(anyLong())).thenReturn(BotLanguage.RU);

        BotI18n i18n = new BotI18n(newTestMessageSource());
        BotKeyboards keyboards = new BotKeyboards(i18n);
        sessionRegistry = new BotSessionRegistry();

        cmdHandler = new ExportBotCommandHandler(
                jobProducerMock, messengerMock, i18n, keyboards,
                sessionRegistry, userUpserterMock, new QueueDisplayBuilder(i18n));

        feedbackServiceMock = mock(com.tcleaner.dashboard.service.FeedbackService.class);
        handler = new ExportBotCallbackHandler(
                jobProducerMock, messengerMock, i18n, keyboards,
                sessionRegistry, userUpserterMock, subscriptionServiceMock, cmdHandler, feedbackServiceMock);
    }

    private InlineKeyboardMarkup chooseTarget(String target) {
        org.mockito.Mockito.clearInvocations(messengerMock);
        cmdHandler.handleMessageText(42L, 42L, target, BotWorkAdmission.IMMEDIATE);
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messengerMock).sendWithKeyboard(eq(42L), anyString(), keyboard.capture());
        return keyboard.getValue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void oldRangeCardCannotExportOrClearNewTarget(boolean back) {
        var rows = chooseTarget("@channel_a").getKeyboard();
        String action = (back ? rows.getLast() : rows.getFirst()).getFirst().getCallbackData();
        chooseTarget("@channel_b");
        handler.handleCallbackSafe(makeCallback(42L, action));
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        assertEquals("channel_b", sessionRegistry.get(42L).getChatId());
        assertEquals(UserSession.State.AWAITING_DATE_CHOICE, sessionRegistry.get(42L).getState());
    }

    @Test
    void returningToSameStepDoesNotReviveOldOrUnscopedButtons() {
        var keyboard = chooseTarget("@channel_a");
        var rows = keyboard.getKeyboard();
        String export = rows.getFirst().getFirst().getCallbackData();
        var session = sessionRegistry.get(42L);
        handler.handleCallbackSafe(makeCallback(42L, ExportBot.CB_DATE_RANGE));
        handler.handleCallbackSafe(makeCallback(42L, ExportBot.CB_BACK_TO_DATE_CHOICE));
        org.mockito.Mockito.clearInvocations(messengerMock);
        for (String action : List.of(export, ExportBot.CB_EXPORT_ALL, ExportBot.CB_BACK_TO_MAIN)) {
            var callback = makeCallback(42L, action);
            callback.setData(action);
            handler.handleCallbackSafe(callback);
        }
        verify(messengerMock, org.mockito.Mockito.times(3)).editMessage(eq(42L), anyInt(),
                contains("@channel_a"), any(InlineKeyboardMarkup.class));
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        assertEquals(UserSession.State.AWAITING_DATE_CHOICE, session.getState());
        assertEquals("channel_a", session.getChatId());
    }

    @Test
    void transientQueueEditFailureWithNoReplacementFinalizesTheMissingReference() {
        var keyboard = chooseTarget("@channel_a");
        when(jobProducerMock.enqueue(eq(42L), eq(42L), eq("channel_a"), isNull(), isNull(), isNull(), anyString()))
                .thenReturn("export_card");
        when(messengerMock.tryEditMessageWithOutcome(eq(42L), eq(10), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.RETRYABLE_FAILURE);
        handler.handleCallbackSafe(makeCallback(42L, keyboard.getKeyboard().getFirst().getFirst().getCallbackData()));
        verify(messengerMock).sendWithKeyboardGetId(eq(42L), contains("export_card"), any());
        verify(jobProducerMock).markQueueMessageRefFinal("export_card", true);
        verify(jobProducerMock, never()).storeQueueMsgId(anyString(), anyLong(), anyInt());
    }

    @Test
    void commandCancellationRefusalLeavesCompletedCardIntact() {
        when(jobProducerMock.getQueueMessageRef("export_done"))
                .thenReturn(new ExportJobProducer.QueueMessageRef(42L, 10));
        var rejected = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.TOO_LATE, false);
        cmdHandler.notifyExportCancellation(42L,
                new ExportBotCommandHandler.ExportCancellation("export_done", rejected), false);
        verify(messengerMock, never()).editMessageWithoutKeyboard(eq(42L), eq(10), anyString());
        verify(messengerMock).sendGetId(eq(42L), contains("результата уже началась"));
    }

    @Test
    void settingsCommandLeavesDateModeImmediately() {
        var session = sessionRegistry.get(42L);
        session.setChatId("channel_a");
        session.setState(UserSession.State.AWAITING_FROM_DATE);
        cmdHandler.handleMessageText(42L, 42L, "/settings", BotWorkAdmission.IMMEDIATE);
        assertEquals(UserSession.State.IDLE, session.getState());
        assertNull(session.getChatId());
    }

    @Test
    void topicIsVisibleInRangeAndAcceptanceCards() {
        var keyboard = chooseTarget("https://t.me/channel_a/371");
        when(jobProducerMock.enqueue(eq(42L), eq(42L), eq("channel_a"), eq(371), isNull(), isNull(), anyString()))
                .thenReturn("export_topic");
        handler.handleCallbackSafe(makeCallback(42L, keyboard.getKeyboard().getFirst().getFirst().getCallbackData()));
        verify(messengerMock).sendWithKeyboard(eq(42L), contains("@channel_a/371"), any());
        verify(messengerMock).tryEditMessageWithOutcome(eq(42L), eq(10), contains("@channel_a/371"), any());
    }

    @Test
    void rejectedQueueEditStoresReplacementCardOnly() {
        var keyboard = chooseTarget("@channel_a");
        when(jobProducerMock.enqueue(eq(42L), eq(42L), eq("channel_a"), isNull(), isNull(), isNull(), anyString()))
                .thenReturn("export_card");
        when(messengerMock.tryEditMessageWithOutcome(eq(42L), eq(10), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        when(messengerMock.sendWithKeyboardGetId(eq(42L), contains("export_card"), any())).thenReturn(123);
        handler.handleCallbackSafe(makeCallback(42L, keyboard.getKeyboard().getFirst().getFirst().getCallbackData()));
        verify(jobProducerMock).storeQueueMsgId("export_card", 42L, 123);
        verify(jobProducerMock, never()).storeQueueMsgId("export_card", 42L, 10);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void mainMenuNeverLeavesAnInvisibleDatePrompt(boolean language) {
        var session = sessionRegistry.get(42L);
        session.setChatId("channel_a");
        session.setState(UserSession.State.AWAITING_TO_DATE);
        handler.handleCallbackSafe(makeCallback(42L, language ? ExportBot.CB_LANG_PREFIX + "ru" : BotKeyboards.SETTINGS_BACK));
        assertEquals(UserSession.State.IDLE, session.getState());
        assertNull(session.getChatId());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(BotLanguage.class)
    void endDateFormatIsSeparatedFromThePrompt(BotLanguage lang) {
        var session = sessionRegistry.get(42L);
        session.setChatDisplay("@fixture");
        session.setFromDate("2025-03-02T00:00:00");
        assertThat(cmdHandler.toDatePrompt(lang, session)).contains(" (").doesNotContain("  (");
    }

    @Test
    void impossibleCalendarDateIsRejected() {
        assertNull(BotInputParser.parseDate("29.02.2025"));
        assertNull(BotInputParser.parseDate("31.04.2025"));
        assertNull(BotInputParser.parseDate("01.01.0000"));
        assertEquals(java.time.LocalDate.of(2024, 2, 29), BotInputParser.parseDate("29.02.2024"));
    }

    @Test
    void endBeforeStartKeepsTheStartDateAndAllowsCorrection() {
        var session = sessionRegistry.get(42L);
        session.setChatId("channel_a");
        session.setState(UserSession.State.AWAITING_FROM_DATE);
        cmdHandler.handleMessageText(42L, 42L, "02.03.2025", BotWorkAdmission.IMMEDIATE);
        cmdHandler.handleMessageText(42L, 42L, "01.03.2025", BotWorkAdmission.IMMEDIATE);
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        assertEquals(UserSession.State.AWAITING_TO_DATE, session.getState());
        assertEquals("2025-03-02T00:00:00", session.getFromDate());
        cmdHandler.handleMessageText(42L, 42L, "02.03.2025", BotWorkAdmission.IMMEDIATE);
        verify(jobProducerMock).enqueue(eq(42L), eq(42L), eq("channel_a"), isNull(), anyString(), anyString(), anyString());
    }

    @Test
    void lateCancelDoesNotReplaceFinalStatusOrItsReference() {
        when(jobProducerMock.requestCancelIfCurrent(42L, "export_done"))
                .thenReturn(new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.NOT_ACTIVE, false));
        handler.handleCallbackSafe(makeCallback(42L, ExportBot.CB_CANCEL_EXPORT + ":export_done"));
        verify(messengerMock, never()).editMessageWithoutKeyboard(eq(42L), eq(10), anyString());
        verify(jobProducerMock, never()).storeQueueMsgId(anyString(), anyLong(), anyInt());
    }

    @Test
    void feedbackCallbacksRouteExplicitBlockAndUnblock() {
        when(feedbackServiceMock.moderate(1L, 1L, 42L, true)).thenReturn(true);
        when(feedbackServiceMock.moderate(1L, 1L, 42L, false)).thenReturn(true);
        handler.handleCallbackSafe(makeCallback(1L, "feedback:block:42"));
        handler.handleCallbackSafe(makeCallback(1L, "feedback:unblock:42"));
        verify(feedbackServiceMock).moderate(1L, 1L, 42L, true);
        verify(feedbackServiceMock).moderate(1L, 1L, 42L, false);
        verify(messengerMock).send(1L, "Обратная связь для пользователя 42 запрещена.");
        verify(messengerMock).send(1L, "Обратная связь для пользователя 42 разрешена.");
    }

    @Test
    void rejectedAndMalformedFeedbackCallbacksDoNotSendConfirmation() {
        handler.handleCallbackSafe(makeCallback(2L, "feedback:block:42"));
        handler.handleCallbackSafe(makeCallback(2L, "feedback:unblock:not-an-id"));
        verify(messengerMock, never()).send(anyLong(), anyString());
        verify(feedbackServiceMock).moderate(2L, 2L, 42L, true);
    }

    @Test
    void manualLinkButtonsSaveTheSelectedValueForTheCaller() {
        when(userUpserterMock.preservesLinks(9L)).thenReturn(true, false);

        handler.handleCallbackSafe(makeCallback(9L, BotKeyboards.SETTINGS_LINKS_ENABLE));
        handler.handleCallbackSafe(makeCallback(9L, BotKeyboards.SETTINGS_LINKS_DISABLE));

        verify(userUpserterMock).setPreserveLinks(9L, true);
        verify(userUpserterMock).setPreserveLinks(9L, false);
        verify(messengerMock).editMessage(eq(9L), eq(10), eq("⚙️ Настройки"), argThat(markup ->
                markup.getKeyboard().getFirst().getFirst().getText().equals("🔗 Встроенные ссылки: вкл.")));
        verify(messengerMock).editMessage(eq(9L), eq(10), eq("⚙️ Настройки"), argThat(markup ->
                markup.getKeyboard().getFirst().getFirst().getText().equals("🔗 Встроенные ссылки: выкл.")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(BotLanguage.class)
    void selectingAFlagControlsLaterFeedbackSettingsAndButtons(BotLanguage lang) {
        long owner = 42L;
        var repo = mock(com.tcleaner.dashboard.repository.BotUserRepository.class);
        var stored = new java.util.concurrent.atomic.AtomicReference<com.tcleaner.dashboard.domain.BotUser>();
        when(repo.findById(owner)).thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        when(repo.save(any())).thenAnswer(invocation -> {
            com.tcleaner.dashboard.domain.BotUser user = invocation.getArgument(0);
            stored.set(user);
            return user;
        });
        var users = new BotUserUpserter(repo);
        var i18n = new BotI18n(newTestMessageSource());
        var keyboards = new BotKeyboards(i18n);
        var commands = new ExportBotCommandHandler(
                jobProducerMock, messengerMock, i18n, keyboards, sessionRegistry, users, new QueueDisplayBuilder(i18n));
        var callbacks = new ExportBotCallbackHandler(jobProducerMock, messengerMock, i18n,
                keyboards, sessionRegistry, users, subscriptionServiceMock, commands, feedbackServiceMock);

        callbacks.handleCallbackSafe(makeCallback(owner, ExportBot.CB_LANG_PREFIX + lang.getCode()));
        users.upsert(owner, "example", "Example", java.time.Instant.now());
        // Build a fresh resolver for the next update rather than remembering the flag in the handler.
        assertEquals(lang, new BotUserUpserter(repo).resolveLanguage(owner));
        commands.handleMessageText(owner, owner, "/feedback", BotWorkAdmission.IMMEDIATE);
        commands.handleMessageText(owner, owner, "/settings", BotWorkAdmission.IMMEDIATE);
        callbacks.handleCallbackSafe(makeCallback(owner, ExportBot.CB_SETTINGS_LANGUAGE));

        verify(messengerMock).send(owner, i18n.msg(lang, "bot.feedback.usage"));
        verify(messengerMock).setChatCommands(eq(owner), argThat(items ->
                items.stream().anyMatch(cmd -> "feedback".equals(cmd.getCommand())
                        && cmd.getDescription().equals(i18n.msg(lang, "bot.command.feedback")))));
        verify(messengerMock).sendWithKeyboard(eq(owner), eq(i18n.msg(lang, "bot.settings.title")), argThat(markup ->
                markup.getKeyboard().stream().flatMap(java.util.Collection::stream)
                        .anyMatch(button -> button.getText().equals(i18n.msg(lang, "bot.settings.change_language")))));
        verify(messengerMock).editMessage(eq(owner), eq(10), eq(i18n.msg(lang, "bot.start.choose_language")), any());
    }

    @Test
    void selectingLanguageNeverChangesTheCommandMenuOfAnotherChat() {
        CallbackQuery callback = makeCallback(9L, ExportBot.CB_LANG_PREFIX + "de");
        ((Message) callback.getMessage()).setChat(Chat.builder().id(88L).type("private").build());
        handler.handleCallbackSafe(callback);

        verify(userUpserterMock).setLanguage(9L, "de");
        verify(messengerMock, never()).setChatCommands(anyLong(), any());
    }

    @Test
    void openingStartNeverChangesTheCommandMenuOfAnotherChat() {
        when(userUpserterMock.getLanguage(9L)).thenReturn(Optional.of("de"));
        var i18n = new BotI18n(newTestMessageSource());
        var commands = new ExportBotCommandHandler(jobProducerMock, messengerMock, i18n,
                new BotKeyboards(i18n), sessionRegistry, userUpserterMock, new QueueDisplayBuilder(i18n));
        commands.handleMessageText(88L, 9L, "/start", BotWorkAdmission.IMMEDIATE);
        verify(messengerMock, never()).setChatCommands(anyLong(), any());
        verify(messengerMock).sendWithKeyboard(eq(88L), eq(i18n.msg(BotLanguage.DE, "bot.start.help")), any());
    }

    private static ReloadableResourceBundleMessageSource newTestMessageSource() {
        ReloadableResourceBundleMessageSource src = new ReloadableResourceBundleMessageSource();
        src.setBasename("classpath:bot_messages");
        src.setDefaultEncoding(StandardCharsets.UTF_8.name());
        src.setFallbackToSystemLocale(false);
        src.setDefaultLocale(Locale.ENGLISH);
        return src;
    }

    private CallbackQuery makeCallback(long userId, String data) {
        Message msg = new Message();
        msg.setMessageId(10);
        msg.setChat(Chat.builder().id(userId).type("private").build());

        User user = User.builder().id(userId).firstName("Test").isBot(false).build();
        CallbackQuery cb = new CallbackQuery();
        cb.setId("cb_id");
        cb.setFrom(user);
        cb.setData(data != null && BotKeyboards.isRangeAction(data) ? sessionRegistry.get(userId).bind(data) : data);
        cb.setMessage(msg);
        return cb;
    }

    private CallbackQuery makeCallbackNoMessage(long userId, String data) {
        User user = User.builder().id(userId).firstName("Test").isBot(false).build();
        CallbackQuery cb = new CallbackQuery();
        cb.setId("cb_no_msg");
        cb.setFrom(user);
        cb.setData(data);
        return cb;
    }

    @Nested
    @DisplayName("Обработка ошибок (handleCallbackSafe catch-block)")
    class ErrorHandling {

        @Test
        @DisplayName("Исключение в handleCallback: answerCallback + отправка ошибки пользователю")
        void exceptionInHandleCallbackNotifiesUser() {
            doThrow(new RuntimeException("boom"))
                    .when(messengerMock).answerCallback(anyString());

            CallbackQuery cb = makeCallback(42L, ExportBot.CB_EXPORT_ALL);
            handler.handleCallbackSafe(cb);

            // catch-block должен попытаться ещё раз ответить на callback
            verify(messengerMock).send(eq(42L), anyString());
        }

        @Test
        @DisplayName("Исключение без Message: send пользователю не вызывается")
        void exceptionWithoutMessageSkipsSend() {
            doThrow(new RuntimeException("no msg"))
                    .when(messengerMock).answerCallback(anyString());

            CallbackQuery cb = makeCallbackNoMessage(42L, ExportBot.CB_EXPORT_ALL);
            handler.handleCallbackSafe(cb);

            verify(messengerMock, never()).send(anyLong(), anyString());
        }

        @Test
        @DisplayName("Callback без Message (InaccessibleMessage): answerCallback + нет ошибки")
        void callbackWithoutMessageAnswersAndReturns() {
            CallbackQuery cb = makeCallbackNoMessage(99L, ExportBot.CB_EXPORT_ALL);
            handler.handleCallbackSafe(cb);

            verify(messengerMock).answerCallback("cb_no_msg");
            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), anyString(), any());
        }
    }

    @Nested
    @DisplayName("Switch-кейсы callback (непокрытые)")
    class UncoveredSwitchCases {

        @Test
        @DisplayName("CB_BACK_TO_MAIN сбрасывает сессию и показывает главное меню")
        void backToMain() {
            handler.handleCallbackSafe(makeCallback(1L, ExportBot.CB_BACK_TO_MAIN));

            verify(messengerMock).editMessage(eq(1L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_BACK_TO_DATE_CHOICE сбрасывает даты и показывает меню выбора диапазона")
        void backToDateChoice() {
            UserSession s = sessionRegistry.get(2L);
            s.setChatDisplay("@ch");
            s.setState(UserSession.State.AWAITING_FROM_DATE);

            handler.handleCallbackSafe(makeCallback(2L, ExportBot.CB_BACK_TO_DATE_CHOICE));

            verify(messengerMock).editMessage(eq(2L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_BACK_TO_FROM_DATE сбрасывает toDate и показывает ввод начальной даты")
        void backToFromDate() {
            UserSession s = sessionRegistry.get(3L);
            s.setChatDisplay("@ch");
            s.setState(UserSession.State.AWAITING_TO_DATE);

            handler.handleCallbackSafe(makeCallback(3L, ExportBot.CB_BACK_TO_FROM_DATE));

            verify(messengerMock).editMessage(eq(3L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_SETTINGS_OPEN показывает меню настроек")
        void settingsOpen() {
            handler.handleCallbackSafe(makeCallback(4L, ExportBot.CB_SETTINGS_OPEN));

            verify(messengerMock).editMessage(eq(4L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_LAST_24H запускает quickRangeExport за 1 день")
        void last24h() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), any(), any(), anyString(), anyString(), isNull(), isNull(), anyString(), anyString()))
                    .thenReturn("tid");
            when(jobProducerMock.isLikelyCached(any())).thenReturn(false);
            when(jobProducerMock.getQueueLength()).thenReturn(0L);
            when(jobProducerMock.hasActiveProcessingJob()).thenReturn(false);
            when(messengerMock.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenReturn(5);

            UserSession s = sessionRegistry.get(5L);
            s.setChatId("ch");
            s.setChatDisplay("@ch");
            s.setState(UserSession.State.AWAITING_DATE_CHOICE);

            handler.handleCallbackSafe(makeCallback(5L, ExportBot.CB_LAST_24H));

            var start = org.mockito.ArgumentCaptor.forClass(String.class);
            var end = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(jobProducerMock).enqueue(eq(5L), eq(5L), eq("ch"), isNull(), start.capture(), end.capture(),
                    isNull(), isNull(), eq("❌ Отменить экспорт"), eq("24h"));
            assertThat(java.time.Duration.between(java.time.LocalDateTime.parse(start.getValue()),
                    java.time.LocalDateTime.parse(end.getValue()))).isEqualTo(java.time.Duration.ofHours(24));
        }

        @Test
        @DisplayName("CB_LAST_7D запускает quickRangeExport за 7 дней")
        void last7d() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), any(), any(), anyString(), anyString(), isNull(), isNull(), anyString(), anyString()))
                    .thenReturn("tid");
            when(jobProducerMock.isLikelyCached(any())).thenReturn(false);
            when(jobProducerMock.getQueueLength()).thenReturn(0L);
            when(jobProducerMock.hasActiveProcessingJob()).thenReturn(false);
            when(messengerMock.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenReturn(5);

            UserSession s = sessionRegistry.get(6L);
            s.setChatId("ch2");
            s.setChatDisplay("@ch2");
            s.setState(UserSession.State.AWAITING_DATE_CHOICE);

            handler.handleCallbackSafe(makeCallback(6L, ExportBot.CB_LAST_7D));

            var start = org.mockito.ArgumentCaptor.forClass(String.class);
            var end = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(jobProducerMock).enqueue(eq(6L), eq(6L), eq("ch2"), isNull(), start.capture(), end.capture(),
                    isNull(), isNull(), eq("❌ Отменить экспорт"), eq("7d"));
            var from = java.time.LocalDateTime.parse(start.getValue());
            assertThat(from.toLocalTime()).isEqualTo(java.time.LocalTime.MIDNIGHT);
            assertThat(from.toLocalDate()).isEqualTo(java.time.LocalDateTime.parse(end.getValue())
                    .toLocalDate().minusDays(6));
        }

        @Test
        @DisplayName("Неизвестный callback: нет editMessage")
        void unknownCallback() {
            handler.handleCallbackSafe(makeCallback(7L, "unknown_cb_xyz"));

            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), anyString(), any());
        }

        @Test
        @DisplayName("Устаревший LAST_24H при IDLE не запускает экспорт")
        void staleQuickRangeIgnoredWhenIdle() {
            UserSession s = sessionRegistry.get(8L);
            s.setChatId("ch");
            s.setChatDisplay("@ch");
            // state остаётся IDLE

            handler.handleCallbackSafe(makeCallback(8L, ExportBot.CB_LAST_24H));

            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), any(), any(), any(), any(), anyString());
            verify(messengerMock).sendWithKeyboard(eq(8L), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("cancel_export:taskId отменяет только если taskId = active")
        void cancelBoundToActiveTaskId() {
            when(jobProducerMock.requestCancelIfCurrent(9L, "export_abc"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));
            when(jobProducerMock.storeQueueMsgId("export_abc", 9L, 10)).thenReturn(true);

            handler.handleCallbackSafe(makeCallback(9L, ExportBot.CB_CANCEL_EXPORT + ":export_abc"));

            verify(jobProducerMock).requestCancelIfCurrent(9L, "export_abc");
            verify(jobProducerMock).completeCancelRequest(eq(9L), eq("export_abc"), any(), eq(false));
            verify(jobProducerMock).storeQueueMsgId("export_abc", 9L, 10);
            verify(jobProducerMock, never()).getActiveExport(anyLong());
            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(messengerMock).editMessageWithoutKeyboard(eq(9L), anyInt(), contains("Запрос на отмену"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(9L), anyInt(), contains("отменён"));
        }

        @Test
        @DisplayName("cancel_export:старый taskId не трогает новый активный экспорт")
        void cancelWrongTaskIdDoesNotCancel() {
            when(jobProducerMock.requestCancelIfCurrent(10L, "export_old"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.NOT_ACTIVE, false));

            handler.handleCallbackSafe(makeCallback(10L, ExportBot.CB_CANCEL_EXPORT + ":export_old"));

            verify(jobProducerMock).requestCancelIfCurrent(10L, "export_old");
            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(messengerMock).send(eq(10L), contains("активн"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(10L), anyInt(), anyString());
        }

        @Test
        @DisplayName("Кнопка при начавшейся отправке честно сообщает, что отменить уже нельзя")
        void cancelDuringSendingExplainsThatItIsTooLate() {
            when(jobProducerMock.requestCancelIfCurrent(12L, "export_sending"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.TOO_LATE, false));

            handler.handleCallbackSafe(makeCallback(12L, ExportBot.CB_CANCEL_EXPORT + ":export_sending"));

            verify(messengerMock).send(eq(12L), contains("результата уже началась"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(12L), anyInt(), anyString());
            verify(jobProducerMock, never()).completeCancelRequest(anyLong(), anyString(), any(), anyBoolean());
        }

        @Test
        @DisplayName("Кнопка сообщает об отмене очереди после подтверждения остановки")
        void queuedCancelShowsTerminalStateOnlyAfterCompletion() {
            when(jobProducerMock.requestCancelIfCurrent(13L, "export_queued"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, true));
            when(jobProducerMock.storeQueueMsgId("export_queued", 13L, 10)).thenReturn(true);
            when(jobProducerMock.isJobCancelled("export_queued")).thenReturn(false, true);

            handler.handleCallbackSafe(makeCallback(13L, ExportBot.CB_CANCEL_EXPORT + ":export_queued"));

            InOrder order = inOrder(jobProducerMock, messengerMock);
            order.verify(jobProducerMock).requestCancelIfCurrent(13L, "export_queued");
            order.verify(messengerMock).editMessageWithoutKeyboard(
                    eq(13L), anyInt(), contains("Запрос на отмену"));
            order.verify(jobProducerMock).completeCancelRequest(
                    eq(13L), eq("export_queued"), any(), eq(false));
            order.verify(jobProducerMock).isJobCancelled("export_queued");
            order.verify(messengerMock).editMessageWithoutKeyboard(
                    eq(13L), anyInt(), contains("отменён"));
        }

        @Test
        @DisplayName("Кнопка сообщает об отмене, если worker завершил её до ответа")
        void callbackObservesWorkerFinalizedBeforeResponse() {
            when(jobProducerMock.requestCancelIfCurrent(14L, "export_already_stopped"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));
            when(jobProducerMock.storeQueueMsgId("export_already_stopped", 14L, 10)).thenReturn(true);
            when(jobProducerMock.isJobCancelled("export_already_stopped")).thenReturn(true);

            handler.handleCallbackSafe(makeCallback(
                    14L, ExportBot.CB_CANCEL_EXPORT + ":export_already_stopped"));

            verify(messengerMock, atLeastOnce()).editMessageWithoutKeyboard(
                    eq(14L), anyInt(), contains("✅ Экспорт export_already_stopped отменён."));
            verify(messengerMock, never()).editMessageWithoutKeyboard(
                    eq(14L), anyInt(), contains("Запрос на отмену"));
            verify(jobProducerMock).completeCancelRequest(
                    eq(14L), eq("export_already_stopped"), any(), eq(false));
        }

        @Test
        @DisplayName("Кнопка помечает отсутствие ссылки финальным, если запись не удалась")
        void queuedCallbackMarksFailedMessageReferenceAsFinal() {
            when(jobProducerMock.requestCancelIfCurrent(15L, "export_callback_store_failure"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, true));
            when(jobProducerMock.storeQueueMsgId("export_callback_store_failure", 15L, 10))
                    .thenReturn(false);
            when(jobProducerMock.isJobCancelled("export_callback_store_failure")).thenReturn(false, true);

            handler.handleCallbackSafe(makeCallback(
                    15L, ExportBot.CB_CANCEL_EXPORT + ":export_callback_store_failure"));

            verify(jobProducerMock).completeCancelRequest(
                    eq(15L), eq("export_callback_store_failure"), any(), eq(true));
            verify(messengerMock).editMessageWithoutKeyboard(
                    eq(15L), anyInt(), contains("✅ Экспорт export_callback_store_failure отменён."));
        }
    }

    @Nested
    @DisplayName("handleLanguageCallback")
    class LanguageCallback {

        @Test
        @DisplayName("Неизвестный код языка: нет editMessage")
        void unknownLanguageCode() {
            handler.handleCallbackSafe(makeCallback(10L, ExportBot.CB_LANG_PREFIX + "xx"));

            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), anyString(), any());
        }

        @Test
        @DisplayName("RuntimeException при сохранении: send с ошибкой, нет editMessage")
        void runtimeExceptionOnSave() {
            doThrow(new RuntimeException("DB down"))
                    .when(userUpserterMock).setLanguage(anyLong(), anyString());

            handler.handleCallbackSafe(makeCallback(11L, ExportBot.CB_LANG_PREFIX + "ru"));

            verify(messengerMock).send(eq(11L), anyString());
            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), anyString(), any());
        }

        @Test
        @DisplayName("Валидный язык ru: editMessage с главным меню")
        void validLanguageRu() {
            handler.handleCallbackSafe(makeCallback(12L, ExportBot.CB_LANG_PREFIX + "ru"));

            verify(userUpserterMock).setLanguage(eq(12L), eq("ru"));
            verify(messengerMock).editMessage(eq(12L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }
    }

    @Nested
    @DisplayName("handleSubConfirmCallback")
    class SubConfirmCallback {

        @Test
        void onlyTheCurrentPromptCanConfirmEvenWhenAnOlderButtonStillExists() {
            ChatSubscription sub = new ChatSubscription();
            sub.setBotUserId(23L);
            sub.setConfirmSentAt(java.time.Instant.now());
            sub.setConfirmToken("current");
            when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(sub));
            handler.handleCallbackSafe(makeCallback(23L, "sub_confirm:5:old"));
            handler.handleCallbackSafe(makeCallback(23L, "sub_confirm:5"));
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong());
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong(), anyString());
            handler.handleCallbackSafe(makeCallback(23L, "sub_confirm:5:current"));
            verify(subscriptionServiceMock).confirmReceived(5L, "current");
        }

        @Test
        void oldPromptWithoutPendingConfirmationCannotChangeTheSubscription() {
            ChatSubscription sub = new ChatSubscription();
            sub.setBotUserId(23L);
            sub.setStatus(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE);
            when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(sub));
            handler.handleCallbackSafe(makeCallback(23L, ExportBot.CB_SUB_CONFIRM_PREFIX + "5"));
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong());
            verify(messengerMock).editMessage(eq(23L), anyInt(), anyString(), isNull());
        }

        @Test
        @DisplayName("Некорректный id (не число): сообщение об ошибке")
        void invalidId() {
            handler.handleCallbackSafe(makeCallback(20L, ExportBot.CB_SUB_CONFIRM_PREFIX + "abc"));

            verify(messengerMock).editMessage(eq(20L), anyInt(), anyString(), isNull());
            verify(subscriptionServiceMock, never()).findById(anyLong());
        }

        @Test
        @DisplayName("Подписка не найдена (empty): сообщение not_found")
        void subscriptionNotFound() {
            when(subscriptionServiceMock.findById(99L)).thenReturn(Optional.empty());

            handler.handleCallbackSafe(makeCallback(21L, ExportBot.CB_SUB_CONFIRM_PREFIX + "99"));

            verify(messengerMock).editMessage(eq(21L), anyInt(), anyString(), isNull());
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong());
        }

        @Test
        @DisplayName("Подписка принадлежит другому user: сообщение not_found")
        void subscriptionWrongOwner() {
            ChatSubscription sub = new ChatSubscription();
            sub.setBotUserId(999L);
            when(subscriptionServiceMock.findById(1L)).thenReturn(Optional.of(sub));

            handler.handleCallbackSafe(makeCallback(22L, ExportBot.CB_SUB_CONFIRM_PREFIX + "1"));

            verify(messengerMock).editMessage(eq(22L), anyInt(), anyString(), isNull());
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong());
        }

        @Test
        @DisplayName("Валидная подписка: confirmReceived + сообщение ok")
        void validSubscription() {
            ChatSubscription sub = new ChatSubscription();
            sub.setBotUserId(23L);
            sub.setConfirmSentAt(java.time.Instant.now());
            when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(sub));

            handler.handleCallbackSafe(makeCallback(23L, ExportBot.CB_SUB_CONFIRM_PREFIX + "5"));

            verify(subscriptionServiceMock).confirmReceived(5L);
            verify(messengerMock).editMessage(eq(23L), anyInt(), anyString(), isNull());
        }

        @Test
        @DisplayName("NoSuchElementException: сообщение not_found")
        void noSuchElement() {
            when(subscriptionServiceMock.findById(anyLong()))
                    .thenThrow(new NoSuchElementException());

            handler.handleCallbackSafe(makeCallback(24L, ExportBot.CB_SUB_CONFIRM_PREFIX + "7"));

            verify(messengerMock).editMessage(eq(24L), anyInt(), anyString(), isNull());
        }
    }

    @Nested
    @DisplayName("State guard + cancel taskId branches")
    class StateAndCancelBranches {

        private void prepareEnqueueMocks() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), any(), any(), any(), any(), anyString()))
                    .thenReturn("tid");
            when(jobProducerMock.isLikelyCached(any())).thenReturn(false);
            when(jobProducerMock.getQueueLength()).thenReturn(0L);
            when(jobProducerMock.hasActiveProcessingJob()).thenReturn(false);
            when(messengerMock.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenReturn(5);
        }

        @Test
        @DisplayName("CB_LAST_3D / CB_LAST_30D при AWAITING_DATE_CHOICE запускают экспорт")
        void quickRangesWithValidState() {
            prepareEnqueueMocks();
            when(jobProducerMock.enqueue(anyLong(), anyLong(), any(), any(), anyString(), anyString(),
                    isNull(), isNull(), anyString(), anyString())).thenReturn("tid");
            UserSession s3 = sessionRegistry.get(31L);
            s3.setChatId("c3");
            s3.setChatDisplay("@c3");
            s3.setState(UserSession.State.AWAITING_DATE_CHOICE);
            handler.handleCallbackSafe(makeCallback(31L, ExportBot.CB_LAST_3D));
            verify(jobProducerMock).enqueue(eq(31L), eq(31L), eq("c3"), isNull(), anyString(), anyString(),
                    isNull(), isNull(), eq("❌ Отменить экспорт"), eq("3d"));

            UserSession s30 = sessionRegistry.get(32L);
            s30.setChatId("c30");
            s30.setChatDisplay("@c30");
            s30.setState(UserSession.State.AWAITING_DATE_CHOICE);
            handler.handleCallbackSafe(makeCallback(32L, ExportBot.CB_LAST_30D));
            verify(jobProducerMock).enqueue(eq(32L), eq(32L), eq("c30"), isNull(), anyString(), anyString(),
                    isNull(), isNull(), eq("❌ Отменить экспорт"), eq("30d"));
        }

        @Test
        @DisplayName("CB_EXPORT_ALL / CB_FROM_START / CB_TO_TODAY требуют нужный state")
        void wizardButtonsRequireState() {
            prepareEnqueueMocks();

            UserSession idle = sessionRegistry.get(40L);
            idle.setChatId("x");
            idle.setChatDisplay("@x");
            handler.handleCallbackSafe(makeCallback(40L, ExportBot.CB_EXPORT_ALL));
            verify(jobProducerMock, never()).enqueue(eq(40L), anyLong(), any(), any(), any(), any(), anyString());

            UserSession choice = sessionRegistry.get(41L);
            choice.setChatId("y");
            choice.setChatDisplay("@y");
            choice.setState(UserSession.State.AWAITING_DATE_CHOICE);
            handler.handleCallbackSafe(makeCallback(41L, ExportBot.CB_EXPORT_ALL));
            verify(jobProducerMock).enqueue(eq(41L), eq(41L), eq("y"), isNull(), isNull(), isNull(),
                    eq("❌ Отменить экспорт"));

            UserSession wrongFrom = sessionRegistry.get(42L);
            wrongFrom.setChatDisplay("@z");
            wrongFrom.setState(UserSession.State.AWAITING_DATE_CHOICE);
            handler.handleCallbackSafe(makeCallback(42L, ExportBot.CB_FROM_START));
            verify(messengerMock).sendWithKeyboard(eq(42L), anyString(), any(InlineKeyboardMarkup.class));

            UserSession from = sessionRegistry.get(43L);
            from.setChatDisplay("@z2");
            from.setState(UserSession.State.AWAITING_FROM_DATE);
            handler.handleCallbackSafe(makeCallback(43L, ExportBot.CB_FROM_START));
            verify(messengerMock).editMessage(eq(43L), anyInt(), contains("конечн"), any(InlineKeyboardMarkup.class));

            UserSession wrongTo = sessionRegistry.get(44L);
            wrongTo.setChatId("t");
            wrongTo.setChatDisplay("@t");
            wrongTo.setState(UserSession.State.AWAITING_FROM_DATE);
            handler.handleCallbackSafe(makeCallback(44L, ExportBot.CB_TO_TODAY));
            verify(jobProducerMock, never()).enqueue(eq(44L), anyLong(), any(), any(), any(), any(), anyString());

            UserSession to = sessionRegistry.get(45L);
            to.setChatId("t2");
            to.setChatDisplay("@t2");
            to.setState(UserSession.State.AWAITING_TO_DATE);
            handler.handleCallbackSafe(makeCallback(45L, ExportBot.CB_TO_TODAY));
            verify(jobProducerMock).enqueue(eq(45L), eq(45L), eq("t2"), isNull(), isNull(), isNull(),
                    eq("❌ Отменить экспорт"));
        }

        @Test
        @DisplayName("BACK_TO_DATE_CHOICE принимает AWAITING_TO_DATE; BACK_TO_FROM_DATE отвергает IDLE")
        void backButtonsStateBranches() {
            UserSession to = sessionRegistry.get(50L);
            to.setChatDisplay("@b");
            to.setState(UserSession.State.AWAITING_TO_DATE);
            handler.handleCallbackSafe(makeCallback(50L, ExportBot.CB_BACK_TO_DATE_CHOICE));
            verify(messengerMock).editMessage(eq(50L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));

            UserSession idle = sessionRegistry.get(51L);
            idle.setChatDisplay("@b2");
            handler.handleCallbackSafe(makeCallback(51L, ExportBot.CB_BACK_TO_FROM_DATE));
            verify(messengerMock).sendWithKeyboard(eq(51L), anyString(), any(InlineKeyboardMarkup.class));
            verify(messengerMock, never()).editMessage(eq(51L), anyInt(), anyString(), any());
        }

        @Test
        @DisplayName("cancel_export: пустой taskId или нет active → no_active, без cancelExport")
        void cancelBlankOrMissingActive() {
            handler.handleCallbackSafe(makeCallback(60L, ExportBot.CB_CANCEL_EXPORT + ":"));
            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(jobProducerMock, never()).cancelExportIfCurrent(anyLong(), anyString());
            verify(messengerMock).send(eq(60L), contains("активн"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(60L), anyInt(), anyString());

            when(jobProducerMock.requestCancelIfCurrent(61L, "export_x"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.NOT_ACTIVE, false));
            handler.handleCallbackSafe(makeCallback(61L, ExportBot.CB_CANCEL_EXPORT + ":export_x"));
            verify(jobProducerMock, never()).cancelExport(eq(61L));
            verify(messengerMock).send(eq(61L), contains("активн"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(61L), anyInt(), anyString());
        }

        @Test
        @DisplayName("CB_FROM_START при AWAITING_TO_DATE очищает fromDate и не шлёт session_expired")
        void fromStartAcceptedWhileAwaitingToDate() {
            UserSession session = sessionRegistry.get(80L);
            session.setChatDisplay("@chan");
            session.setFromDate("2024-01-01T00:00:00");
            session.setState(UserSession.State.AWAITING_TO_DATE);

            handler.handleCallbackSafe(makeCallback(80L, ExportBot.CB_FROM_START));

            assertEquals(UserSession.State.AWAITING_TO_DATE, session.getState());
            assertNull(session.getFromDate());
            verify(messengerMock, never()).send(eq(80L), contains("истекла"));
            verify(messengerMock).editMessage(
                    eq(80L), anyInt(), contains("конечн"), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("cancel в окне BLMOVE: processing=false и пустые очереди всё равно ставят флаг")
        void cancelDuringBlmoveWindowSetsFlagBeforeDeletingActiveKey() {
            long userId = 91L;
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            @SuppressWarnings("unchecked")
            ValueOperations<String, String> valueOps = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(valueOps);
            when(valueOps.get("active_export:" + userId)).thenReturn("export_abc");
            when(valueOps.get("job_json:export_abc")).thenReturn(null);
            // getActiveExport в этом окне удалил бы ключ: processing нет, обе очереди пустые.
            when(redis.executePipelined(any(SessionCallback.class))).thenReturn(
                    Arrays.asList(false, false, false, 0L, 0L, false));

            List<String> ops = new ArrayList<>();
            doAnswer(inv -> {
                ops.add("set:" + inv.getArgument(0));
                return null;
            }).when(valueOps).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
            when(redis.delete(anyString())).thenAnswer(inv -> {
                ops.add("delete:" + inv.getArgument(0));
                return Boolean.TRUE;
            });

            @SuppressWarnings("unchecked")
            ObjectProvider<StatsStreamPublisher> noPublisher = mock(ObjectProvider.class);
            when(noPublisher.getIfAvailable()).thenReturn(null);
            ExportJobProducer realProducer = new ExportJobProducer(
                    redis, new ObjectMapper().registerModule(new JavaTimeModule()), "telegram_export", noPublisher,
                    mock(BotUserUpserter.class), mock(ExportAccess.class));

            BotI18n i18n = new BotI18n(newTestMessageSource());
            BotKeyboards keyboards = new BotKeyboards(i18n);
            BotSessionRegistry registry = new BotSessionRegistry();
            ExportBotCommandHandler cmdHandler = new ExportBotCommandHandler(
                    realProducer, messengerMock, i18n, keyboards,
                    registry, userUpserterMock, new QueueDisplayBuilder(i18n));
            ExportBotCallbackHandler realHandler = new ExportBotCallbackHandler(
                    realProducer, messengerMock, i18n, keyboards,
                    registry, userUpserterMock, subscriptionServiceMock, cmdHandler, mock(com.tcleaner.dashboard.service.FeedbackService.class));

            when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                    eq(List.of("active_export:" + userId, "cancel_export:export_abc",
                            "job:completed:export_abc", "job:failed:export_abc",
                            "job:sending:export_abc", "job:cancelled_event:export_abc", "job:delivery-started:export_abc",
                            "recovery:review:blocked:export_abc")),
                    eq("export_abc"))).thenAnswer(inv -> {
                ops.add("atomic:cancel-and-release");
                return 1L;
            });
            realHandler.handleCallbackSafe(makeCallback(userId, ExportBot.CB_CANCEL_EXPORT + ":export_abc"));

            assertTrue(ops.contains("atomic:cancel-and-release"), "atomic cancel not executed: " + ops);
            verify(redis, never()).executePipelined(any(SessionCallback.class));
            verify(valueOps, never()).set(
                    eq("cancel_export:export_abc"), eq("1"), eq(60L), eq(TimeUnit.MINUTES));
            verify(redis, never()).delete("active_export:" + userId);
            verify(messengerMock).editMessageWithoutKeyboard(eq(userId), anyInt(), contains("Запрос на отмену"));
        }

        @Test
        @DisplayName("CB_DATE_RANGE при валидном state переводит в AWAITING_FROM_DATE")
        void dateRangeValidState() {
            UserSession s = sessionRegistry.get(70L);
            s.setChatDisplay("@dr");
            s.setState(UserSession.State.AWAITING_DATE_CHOICE);
            handler.handleCallbackSafe(makeCallback(70L, ExportBot.CB_DATE_RANGE));
            verify(messengerMock).editMessage(eq(70L), anyInt(), contains("начальн"), any(InlineKeyboardMarkup.class));
            org.junit.jupiter.api.Assertions.assertEquals(UserSession.State.AWAITING_FROM_DATE, s.getState());
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void confirmationLeavesOtherPendingButtonsIntact(boolean archive) {
        var sub = ChatSubscription.builder().id(5L).botUserId(23L).confirmSentAt(java.time.Instant.now()).confirmToken("gfirst").build();
        var other = ChatSubscription.builder().id(6L).botUserId(23L).confirmSentAt(java.time.Instant.now()).confirmToken("gsecond")
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build();
        when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(sub));
        when(subscriptionServiceMock.listForUser(23L)).thenReturn(List.of(other));
        var cb = makeCallback(23L, BotKeyboards.confirmationAction(5L, "gfirst", archive));
        var keyboard = new BotKeyboards(new BotI18n(newTestMessageSource()));
        var first = keyboard.subConfirmKeyboard(BotLanguage.EN,5L,"gfirst").getKeyboard().getFirst();
        var second = keyboard.subConfirmKeyboard(BotLanguage.EN,6L,"gsecond").getKeyboard().getFirst();
        Message message = (Message) cb.getMessage();
        message.setText("1. @first\n2. @second");
        var both = new org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow();
        both.addAll(first);
        both.addAll(second);
        message.setReplyMarkup(InlineKeyboardMarkup.builder().keyboardRow(both).build());
        handler.handleCallbackSafe(cb);
        if (archive) {
            verify(subscriptionServiceMock).archiveFromConfirmation(5L, "gfirst");
        } else {
            verify(subscriptionServiceMock).confirmReceived(5L, "gfirst");
        }
        verify(subscriptionServiceMock, never()).confirmReceived(6L, "gsecond");
        var captured = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messengerMock).tryEditMessage(eq(23L), anyInt(), eq(message.getText()), captured.capture());
        assertThat(captured.getValue().getKeyboard()).containsExactly(second);
    }

    @Test
    void regroupedRemindersKeepOnlyStillPendingActionsAfterArchive() {
        var keyboard = new BotKeyboards(new BotI18n(newTestMessageSource()));
        var now = java.time.Instant.now();
        var archived = ChatSubscription.builder().id(5L).botUserId(23L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ARCHIVED).build();
        var saved = ChatSubscription.builder().id(6L).botUserId(23L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build();
        var pending = ChatSubscription.builder().id(7L).botUserId(23L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE)
                .confirmSentAt(now).confirmToken("third").build();
        when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(ChatSubscription.builder()
                .id(5L).botUserId(23L).confirmSentAt(now).confirmToken("first").build()));
        when(subscriptionServiceMock.listForUser(23L)).thenReturn(List.of(archived, saved, pending));

        // The original prompts were separate, so their tokens have no group prefix.
        var tokens = new java.util.LinkedHashMap<Long, String>();
        tokens.put(5L, "first");
        tokens.put(6L, "second");
        tokens.put(7L, "third");
        var markup = keyboard.confirmationChoices(BotLanguage.RU, tokens);
        var cb = makeCallback(23L, markup.getKeyboard().getFirst().getLast().getCallbackData());
        var message = (Message) cb.getMessage();
        message.setText("1. @first\n2. @second\n3. @third");
        message.setReplyMarkup(markup);

        handler.handleCallbackSafe(cb);

        verify(subscriptionServiceMock).archiveFromConfirmation(5L, "first");
        var edited = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messengerMock).tryEditMessage(eq(23L), anyInt(), eq(message.getText()), edited.capture());
        assertThat(edited.getValue().getKeyboard()).containsExactly(markup.getKeyboard().getLast());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void singleArchiveButtonChecksOwnershipAndShowsResult(boolean ownSchedule) {
        var row = ChatSubscription.builder().id(5L).botUserId(ownSchedule ? 23L : 24L)
                .confirmSentAt(java.time.Instant.now()).confirmToken("current").build();
        when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(row));
        var cb = makeCallback(23L, BotKeyboards.confirmationAction(5L, "current", true));
        var i18n = new BotI18n(newTestMessageSource());
        ((Message) cb.getMessage()).setReplyMarkup(new BotKeyboards(i18n)
                .subConfirmKeyboard(BotLanguage.RU, 5L, "current"));

        handler.handleCallbackSafe(cb);

        String key = ownSchedule ? "bot.sub.confirm.archived" : "bot.sub.confirm.not_found";
        verify(messengerMock).editMessage(23L, cb.getMessage().getMessageId(), i18n.msg(BotLanguage.RU, key), null);
        verify(subscriptionServiceMock, org.mockito.Mockito.times(ownSchedule ? 1 : 0))
                .archiveFromConfirmation(5L, "current");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ok", "stale", "missing", "foreign"})
    void finalChoiceChecksOwnerAndAcknowledgesOnlyAValidConfirmation(String state) {
        var cb = makeCallback(23L, "sub_confirm:5:gfirst");
        var i18n = new BotI18n(newTestMessageSource());
        var message = (Message) cb.getMessage();
        message.setReplyMarkup(new BotKeyboards(i18n).subConfirmKeyboard(BotLanguage.RU, 5L, "gfirst"));
        if (!state.equals("missing")) {
            var row = ChatSubscription.builder().id(5L).botUserId(state.equals("foreign") ? 24L : 23L).build();
            when(subscriptionServiceMock.findById(5L)).thenReturn(Optional.of(row));
        }
        if (state.equals("stale")) {
            when(subscriptionServiceMock.confirmReceived(5L, "gfirst")).thenThrow(new NoSuchElementException());
        }
        handler.handleCallbackSafe(cb);
        if (state.equals("foreign") || state.equals("missing")) {
            verify(subscriptionServiceMock, never()).confirmReceived(anyLong(), anyString());
        }
        if (state.equals("foreign")) {
            verify(messengerMock, never()).tryEditMessage(anyLong(), anyInt(), any(), any());
        } else {
            var key = state.equals("ok") ? "bot.sub.confirm.ok" : "bot.sub.confirm.invalid";
            verify(messengerMock).tryEditMessage(23L, message.getMessageId(), i18n.msg(BotLanguage.RU, key), null);
        }
    }
}
