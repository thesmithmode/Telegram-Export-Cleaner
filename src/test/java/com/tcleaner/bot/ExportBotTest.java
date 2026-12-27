package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.service.FeedbackService;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import com.tcleaner.dashboard.service.subscription.ScheduleAllowance;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportBotTest {

    private ExportJobProducer jobProducerMock;
    private BotMessenger messengerMock;
    private BotUserUpserter userUpserterMock;
    private SubscriptionService subscriptionServiceMock;
    private BotSecurityGate securityGateMock;
    private BotI18n i18n;
    private SimpleMeterRegistry meterRegistry;
    private ExportBot bot;
    private BotSessionRegistry sessionRegistry;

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
        securityGateMock = mock(BotSecurityGate.class);
        when(securityGateMock.isBlocked(anyLong())).thenReturn(false);
        when(securityGateMock.isFlooded(anyLong())).thenReturn(false);

        when(userUpserterMock.getLanguage(anyLong())).thenReturn(Optional.of("ru"));
        when(userUpserterMock.resolveLanguage(anyLong())).thenReturn(BotLanguage.RU);

        when(jobProducerMock.getActiveExport(anyLong())).thenReturn(null);
        when(jobProducerMock.enqueue(anyLong(), anyLong(), any(String.class), isNull(), isNull()))
                .thenReturn("export_test_id");
        when(jobProducerMock.enqueue(anyLong(), anyLong(), any(String.class), any(String.class), any(String.class)))
                .thenReturn("export_test_id");
        when(jobProducerMock.enqueue(anyLong(), anyLong(), any(String.class), any(), isNull(), isNull()))
                .thenReturn("export_test_id");
        when(jobProducerMock.enqueue(anyLong(), anyLong(), any(String.class), any(), any(String.class), any(String.class)))
                .thenReturn("export_test_id");
        when(jobProducerMock.enqueue(anyLong(), anyLong(), any(String.class), any(), any(), any(), anyString()))
                .thenReturn("export_test_id");
        when(jobProducerMock.isLikelyCached(any())).thenReturn(false);
        when(jobProducerMock.getQueueLength()).thenReturn(0L);
        when(jobProducerMock.hasActiveProcessingJob()).thenReturn(false);
        when(messengerMock.tryEditMessageWithOutcome(anyLong(), anyInt(), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.UPDATED);
        when(messengerMock.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenReturn(42);
        when(messengerMock.sendGetId(anyLong(), anyString())).thenReturn(43);
        when(messengerMock.getChatInfo(anyString())).thenAnswer(invocation -> {
            String identifier = invocation.getArgument(0, String.class);
            return chatInfo("supergroup", stripAt(identifier), "Test Chat");
        });

        i18n = new BotI18n(newTestMessageSource());
        meterRegistry = new SimpleMeterRegistry();
        bot = buildBot("https://test.example.com/dashboard/mini-app");
    }

    @Test
    void privateSupportRemainsAvailableDuringExportMaintenance() {
        var dialog = mock(SupportDialog.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "supportDialog", dialog);
        when(jobProducerMock.maintenanceSeconds()).thenReturn(55L);
        when(dialog.action(51,777,"contact:reply")).thenReturn(true);
        var response = createTextMessageUpdate(51,"response");
        when(dialog.reply(51,response.getMessage())).thenReturn(true);
        bot.consume(createCallbackUpdate(51,"contact:reply"));
        bot.consume(response);
        verify(messengerMock).answerCallback("cb_contact:reply");
        verify(jobProducerMock, never()).maintenanceSeconds();
        bot.consume(createCallbackUpdate(51,-100,"supergroup","contact:reply"));
        verify(dialog).action(51,777,"contact:reply");
        bot.consume(createTextMessageUpdate(51,"@example"));
        bot.consume(createCallbackUpdate(51,"unknown"));
        verify(messengerMock,org.mockito.Mockito.times(2)).send(eq(51L),contains("00:00:55"));
        var group = createTextMessageUpdate(51,"response");
        group.getMessage().setChat(Chat.builder().id(-100L).type("supergroup").build());
        bot.consume(group);
        verify(dialog,never()).reply(51,group.getMessage());
        bot.consume(createTextMessageUpdate(51,"sk-proj-synthetic_not_a_real_key1234"));
        verify(messengerMock).deleteSensitiveMessage(51,1);
    }

    @Test
    void discardedKeysAreCleanedUpWithoutProcessingTheCommandOrTouchingOtherChats() {
        String key = "sk-proj-synthetic_not_a_real_key1234";
        when(securityGateMock.isFlooded(51L)).thenReturn(true);
        when(securityGateMock.isBlocked(52L)).thenReturn(true);
        bot.consume(createTextMessageUpdate(51L, key));
        bot.consume(createTextMessageUpdate(52L, key));
        bot.consume(createTextMessageUpdate(53L, "/feedback " + key));
        var group = createTextMessageUpdate(51L, key);
        group.getMessage().setChat(Chat.builder().id(-100L).type("supergroup").build());
        bot.consume(group);
        var caption = createTextMessageUpdate(54L, null);
        caption.getMessage().setCaption(key);
        bot.consume(caption);
        for (long user = 51; user <= 54; user++) verify(messengerMock).deleteSensitiveMessage(user, 1);
        verify(messengerMock, never()).deleteSensitiveMessage(-100L, 1);
        verify(messengerMock, never()).getChatInfo(anyString());
        verify(messengerMock, never()).sendWithKeyboard(eq(51L), anyString(), any());
    }

    @Test
    void blacklistOutageNotifiesPrivateChatWithoutAdmittingExport() {
        when(securityGateMock.isBlocked(57L)).thenReturn(true);
        when(securityGateMock.claimBlacklistUnavailableNotice()).thenReturn(true);

        bot.consume(createTextMessageUpdate(57L, "@chat"));

        verify(messengerMock, timeout(2000)).send(
                57L, i18n.msg(BotLanguage.RU, "bot.error.export_unavailable"));
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @Test
    void blacklistOutageDoesNotSendPrivateNoticeForGroupUpdates() {
        when(securityGateMock.isBlocked(57L)).thenReturn(true);
        Update group = createTextMessageUpdate(57L, "/start");
        group.getMessage().setChat(Chat.builder().id(-100L).type("supergroup").build());

        bot.consume(group);
        bot.consume(createCallbackUpdate(57L, -100L, "supergroup", ExportBot.CB_EXPORT_ALL));

        verify(securityGateMock, never()).claimBlacklistUnavailableNotice();
        verify(messengerMock, never()).send(anyLong(), anyString());
    }

    @Test
    void blacklistOutageRefusesCancellationAndNotifiesItsOwner() {
        when(securityGateMock.isBlocked(57L)).thenReturn(true);
        when(securityGateMock.claimBlacklistUnavailableNotice()).thenReturn(true);

        bot.consume(createTextMessageUpdate(57L, "/cancel"));

        verify(messengerMock, timeout(2000)).send(
                57L, i18n.msg(BotLanguage.RU, "bot.error.export_unavailable"));
        verify(jobProducerMock, never()).currentExportReservation(57L);
    }

    @Test
    void slowCancelBlacklistCheckDoesNotHoldUpTheRestOfThePollingBatch() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", mock(BotAiFlow.class));
        var checking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var otherStarted = new CountDownLatch(1);
        when(securityGateMock.isBlocked(51L)).thenAnswer(call -> {
            checking.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        when(securityGateMock.isBlocked(52L)).thenAnswer(call -> {
            otherStarted.countDown();
            return false;
        });
        try (var caller = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var polling = caller.submit(() -> bot.consume(List.of(
                    createTextMessageUpdate(51L, "/cancel"), createTextMessageUpdate(52L, "/start"))));
            try {
                assertThat(checking.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(otherStarted.await(2, TimeUnit.SECONDS)).isTrue();
                polling.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        } finally {
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingCanProcessAnotherUsersCancelWhileAnAiCallbackIsWaiting() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var sending = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            sending.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        when(ai.stopAnalysis(51L)).thenAnswer(call -> {
            cancelled.countDown();
            return BotAiFlow.CancelNotice.QUEUED;
        });
        bot.getUpdatesConsumer().consume(List.of(
                createCallbackUpdate(42, 42, "private", "ai:add"),
                createTextMessageUpdate(51, "/cancel")));
        try {
            assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void paidSupportRoutesOnlyPrivateCommandsAndDoesNotConsumeExportRequests() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot,"stars",stars);
        when(stars.support(42L,"/terms")).thenReturn(true);
        bot.consume(createTextMessageUpdate(42,"/terms"));
        bot.consume(createTextMessageUpdate(42,"/paysupport"));
        var group = createTextMessageUpdate(42,"/terms");
        group.getMessage().setChat(Chat.builder().id(-100L).type("supergroup").build());
        bot.consume(group);
        verify(stars).support(42L,"/terms");
        verify(messengerMock).sendWithKeyboard(eq(42L), eq(i18n.msg(BotLanguage.RU, "bot.feedback.reply")), any());
        bot.consume(createTextMessageUpdate(42,"@test_chat"));
        verify(messengerMock).sendWithKeyboard(eq(42L),contains("Чат: @test_chat"),any());
    }

    @Test
    void paidSupportAndLanguageSetupNeverReceiveMisplacedCredentials() {
        var stars = mock(BotStars.class);
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot,"stars",stars);
        org.springframework.test.util.ReflectionTestUtils.setField(bot,"aiFlow",ai);
        String key = "sk-proj-synthetic_not_a_real_key1234";
        var caption = createTextMessageUpdate(44,null);
        caption.getMessage().setCaption(key);
        bot.consume(caption);
        bot.consume(createTextMessageUpdate(45,"/paysupport "+key));
        when(userUpserterMock.getLanguage(46L)).thenReturn(Optional.empty());
        bot.consume(createTextMessageUpdate(46,key));
        for (long user=44; user<=46; user++) verify(messengerMock).deleteSensitiveMessage(user,1);
        verify(stars,never()).support(eq(45L),anyString());
        verify(ai,never()).message(any(),any());
    }

    @Test
    void paidConsentIsNotAcknowledgedBeforeAdmission() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return true;
        });
        var update = createCallbackUpdate(42, "ai:charge:consent");
        update.setUpdateId(42);
        try {
            bot.consume(List.of(update));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(bot.nextUpdatesRequest(42).getOffset()).isLessThanOrEqualTo(42);
        } finally {
            release.countDown();
        }
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> bot.nextUpdatesRequest(42).getOffset() == 43);
    }

    @Test
    void saturatedOwnerQueueDefersRecapConsentUntilAdmission() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        var batch = new java.util.ArrayList<Update>();
        for (int id = 1; id <= 16; id++) {
            var filler = createCallbackUpdate(42, "ai:add");
            filler.setUpdateId(id);
            batch.add(filler);
        }
        var consent = createCallbackUpdate(42, "ai:charge:consent");
        consent.setUpdateId(17);
        batch.add(consent);
        try {
            bot.consume(batch);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(bot.nextUpdatesRequest(17).getOffset()).isEqualTo(17);
        } finally {
            release.countDown();
        }
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> bot.nextUpdatesRequest(17).getOffset() == 18);
        verify(ai).callback(eq(consent.getCallbackQuery()), any(), any());
    }

    @Test
    void receiptDatabaseFailurePreventsAcknowledgingThisAndLaterUpdates() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "stars", stars);
        var receipt = new Update();
        receipt.setUpdateId(41);
        var next = new Update();
        next.setUpdateId(42);
        when(stars.handle(receipt)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("offline"))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("still offline"))
                .thenReturn(true);
        when(stars.handle(next)).thenReturn(true);
        bot.consume(List.of(receipt, next));
        assertThat(bot.nextUpdatesRequest(42).getOffset()).isLessThanOrEqualTo(41);
        // The SDK filters IDs <= its last received watermark even when we deliberately
        // ask for the same offset. It calls consume with an empty list in this case.
        bot.consume(List.of());
        assertThat(bot.nextUpdatesRequest(42).getOffset()).isEqualTo(43);
        verify(stars).handle(next);
        verify(stars, org.mockito.Mockito.times(3)).handle(receipt);
    }

    @Test
    void pollingAdmitsTheNextTelegramPageWhileTheOldestHandlerIsStalled() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var oldestStarted = new CountDownLatch(1);
        var releaseOldest = new CountDownLatch(1);
        var laterStarted = new CountDownLatch(1);
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            CallbackQuery callback = call.getArgument(0, CallbackQuery.class);
            if (callback.getFrom().getId() == 1001L) {
                oldestStarted.countDown();
                assertThat(releaseOldest.await(15, TimeUnit.SECONDS)).isTrue();
            } else if (callback.getFrom().getId() == 1101L) {
                laterStarted.countDown();
            }
            return true;
        });

        var firstPage = new java.util.ArrayList<Update>();
        for (int id = 1; id <= 100; id++) {
            Update update = createCallbackUpdate(1000L + id, "ai:add");
            update.setUpdateId(id);
            firstPage.add(update);
        }
        Update later = createCallbackUpdate(1101L, "ai:add");
        later.setUpdateId(101);
        try {
            bot.getUpdatesConsumer().consume(firstPage);
            assertThat(oldestStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // This is the generator path used by BotSession for its next
            // request. Admission must advance the offset despite handler 1.
            assertThat(bot.nextUpdatesRequest(100).getOffset()).isEqualTo(101);
            bot.getUpdatesConsumer().consume(List.of(later));
            assertThat(laterStarted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseOldest.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingOverloadFromOneOwnerLeavesRoomForAnotherOwnersCancellation() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var following = new CountDownLatch(2);
        var accepted = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            String action = call.getArgument(0, CallbackQuery.class).getData();
            accepted.add(action);
            if ("ai:add".equals(action)) {
                started.countDown();
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            }
            if (List.of("ai:keys", "ai:large").contains(action)) {
                following.countDown();
            }
            return true;
        });
        when(ai.stopAnalysis(51L)).thenAnswer(call -> {
            cancelled.countDown();
            return BotAiFlow.CancelNotice.QUEUED;
        });
        var batch = new java.util.ArrayList<Update>();
        for (String action : List.of("ai:add", "ai:keys", "ai:large")) {
            batch.add(createCallbackUpdate(42, 42, "private", action));
        }
        for (int i = 0; i < 300; i++) {
            batch.add(createCallbackUpdate(42, 42, "private", "ai:flood"));
        }
        batch.add(createTextMessageUpdate(51, "/cancel"));
        try (var caller = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var polling = caller.submit(() -> bot.getUpdatesConsumer().consume(batch));
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
                polling.get(3, TimeUnit.SECONDS);
                assertThat(accepted).containsExactly("ai:add");
            } finally {
                release.countDown();
            }
            assertThat(following.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(List.copyOf(accepted).subList(0, 3)).containsExactly("ai:add", "ai:keys", "ai:large");
        } finally {
            bot.shutdownUpdates();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "ai:summary:fixture", "ai:resume:fixture", "ai:retry:fixture", "ai:redeliver:fixture", "ai:smaller:fixture"
    })
    void analysisConfirmationIsDispatchedThroughThePrivateCallbackFlow(String data) {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.callback(any(), any(), any())).thenReturn(true);

        bot.consume(createCallbackUpdate(42L, data));

        verify(ai).callback(any(), any(), any());
        verify(securityGateMock).isAiFlooded(42L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/start", "my instructions"})
    void replyGoesThroughTheAiFlowWithoutChangingItsText(String text) {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.message(any(), any())).thenReturn(true);
        var update = createTextMessageUpdate(42L, text);
        update.getMessage().setReplyToMessage(new Message());

        bot.consume(update);

        verify(ai).message(eq(update.getMessage()), any());
    }

    @Test
    void pollingBoundsTheTotalNumberOfAcceptedUpdatesAcrossOwners() throws Exception {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var started = new CountDownLatch(256);
        var release = new CountDownLatch(1);
        when(ai.callback(any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        var batch = new java.util.ArrayList<Update>();
        for (long owner = 1; owner <= 257; owner++) {
            batch.add(createCallbackUpdate(owner, owner, "private", "ai:add"));
        }
        batch.add(createTextMessageUpdate(258L, "/start"));
        try {
            bot.getUpdatesConsumer().consume(batch);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(meterRegistry.get("bot.consume.overload.dropped").counter().count()).isEqualTo(2);
            verify(messengerMock, timeout(1000)).answerCallback("cb_ai:add");
        } finally {
            release.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void priorityCancellationRequiresAnUnblockedSenderInTheirPrivateChat() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(securityGateMock.isBlocked(57L)).thenReturn(true);
        var wrongChat = createTextMessageUpdate(54L, "/cancel");
        wrongChat.getMessage().setChat(Chat.builder().id(-100L).type("supergroup").build());
        var wrongOwner = createTextMessageUpdate(55L, "/cancel");
        wrongOwner.getMessage().setChat(Chat.builder().id(56L).type("private").build());
        var missingChat = createTextMessageUpdate(58L, "/cancel");
        missingChat.getMessage().setChat(null);
        try {
            bot.consume(List.of(
                    createTextMessageUpdate(0, "/cancel"),
                    createTextMessageUpdate(51L, "/cancellation"),
                    createTextMessageUpdate(52L, null),
                    createTextMessageUpdate(53L, "/cancel@FIXTURE_bot"),
                    createTextMessageUpdate(59L, "/cancel@some_other_bot"),
                    wrongChat, wrongOwner, createTextMessageUpdate(57L, "/cancel"), missingChat));
            verify(ai, org.mockito.Mockito.timeout(3000)).stopAnalysis(53L);
            verify(ai, never()).stopAnalysis(org.mockito.ArgumentMatchers.longThat(owner -> owner != 53L));
        } finally {
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingCanDispatchCommandsWithTheAiFlowDisabled() {
        try {
            bot.consume(List.of(createTextMessageUpdate(51L, "/start")));
            verify(securityGateMock, org.mockito.Mockito.timeout(3000)).isFlooded(51L);
        } finally {
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingCancelsAnOlderExportBeforePublicationAndAcceptsANewerOne() throws Exception {
        bot.consume(createTextMessageUpdate(123L, "@before_cancel"));
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            held.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).doNothing().when(messengerMock).answerCallback("cb_export_all");
        try {
            bot.consume(List.of(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL)));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(createTextMessageUpdate(123L, "/cancel@fixture_bot"),
                    createTextMessageUpdate(123L, "@after_cancel")));
            release.countDown();
            // The new callback can only be issued after Telegram receives the new card.
            verify(messengerMock, timeout(3000)).sendWithKeyboard(eq(123L), contains("@after_cancel"), any());
            bot.consume(List.of(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL)));

            verify(jobProducerMock, timeout(3000)).enqueue(eq(123L), eq(123L), eq("after_cancel"),
                    isNull(), isNull(), isNull(), anyString());
            verify(jobProducerMock, never()).enqueue(eq(123L), eq(123L), eq("before_cancel"),
                    isNull(), isNull(), isNull(), anyString());
        } finally {
            release.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingFinalizesCancellationWhileTheInitialQueueMessageIsStillBeingSent() throws Exception {
        bot.consume(createTextMessageUpdate(123L, "@late_reference"));
        var sending = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reference = new java.util.concurrent.atomic.AtomicReference<ExportJobProducer.QueueMessageRef>();
        doAnswer(call -> {
            sending.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return BotMessenger.EditOutcome.UPDATED;
        }).when(messengerMock).tryEditMessageWithOutcome(eq(123L), eq(777), anyString(), any());
        when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_test_id");
        when(jobProducerMock.requestCancelIfCurrent(123L, "export_test_id")).thenReturn(
                new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false));
        when(jobProducerMock.isJobCancelled("export_test_id")).thenReturn(true);
        when(jobProducerMock.getQueueMessageRef("export_test_id")).thenAnswer(call -> reference.get());
        when(jobProducerMock.storeQueueMsgId("export_test_id", 123L, 777)).thenAnswer(call -> {
            reference.set(new ExportJobProducer.QueueMessageRef(123L, 777));
            return true;
        });
        try {
            bot.consume(List.of(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL)));
            assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(createTextMessageUpdate(123L, "/cancel")));
            verify(jobProducerMock, timeout(3000)).completeCancelRequest(eq(123L), eq("export_test_id"), any(), eq(false));
            assertThat(reference.get()).isNull();
            release.countDown();

            verify(messengerMock, timeout(3000)).tryEditMessageWithoutKeyboardWithOutcome(123L, 777, "✅ Экспорт export_test_id отменён.");
            verify(messengerMock, never()).sendGetId(eq(123L), contains("export_test_id"));
            verify(jobProducerMock, never()).markQueueMessageRefFinal("export_test_id", true);
        } finally {
            release.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void pollingCoalescesAdjacentCancelsButKeepsTheNextCancelAfterAnAcceptedUpdate() throws Exception {
        var checking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(securityGateMock.isBlocked(123L)).thenAnswer(call -> {
            checking.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return false;
        });
        when(jobProducerMock.currentExportReservation(123L)).thenReturn("first", "second");
        when(jobProducerMock.requestCancelIfCurrent(eq(123L), anyString())).thenReturn(
                new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, true));
        try {
            bot.consume(List.of(createTextMessageUpdate(123L, "/cancel"), createTextMessageUpdate(123L, "/cancel"),
                    createTextMessageUpdate(123L, "/start"), createTextMessageUpdate(123L, "/cancel")));
            assertThat(checking.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();

            verify(jobProducerMock, timeout(3000)).requestCancelIfCurrent(123L, "second");
            verify(jobProducerMock).requestCancelIfCurrent(123L, "first");
            verify(jobProducerMock, org.mockito.Mockito.times(2)).currentExportReservation(123L);
        } finally {
            release.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void ordinaryCancellationStillHonorsTheFloodWindow() {
        when(securityGateMock.isFlooded(123L)).thenReturn(true);
        bot.consume(createTextMessageUpdate(123L, "/cancel"));

        verify(jobProducerMock, never()).currentExportReservation(123L);
        verify(messengerMock, never()).send(eq(123L), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.EnumSource(value = ExportJobProducer.CancelStatus.class,
            names = {"TOO_LATE", "NOT_ACTIVE"})
    void absentOrRejectedCancellationPreservesTheSelectedChatAndDate(ExportJobProducer.CancelStatus status) {
        beginDateRange();
        if (status != null) {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("previous_export");
            when(jobProducerMock.requestCancelIfCurrent(123L, "previous_export"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(status, false));
        }

        bot.consume(createTextMessageUpdate(123L, "/cancel"));
        finishDateRange();

        verify(jobProducerMock).enqueue(eq(123L), eq(123L), eq("date_range_chat"),
                isNull(), contains("2024-01-01"), contains("2024-12-31"), anyString());
    }

    @Test
    void failureSelectingTheExportPreservesTheSelectedChatAndDate() {
        beginDateRange();
        when(jobProducerMock.currentExportReservation(123L)).thenThrow(new IllegalStateException("fixture"));

        bot.consume(createTextMessageUpdate(123L, "/cancel"));
        finishDateRange();

        verify(jobProducerMock).enqueue(eq(123L), eq(123L), eq("date_range_chat"),
                isNull(), contains("2024-01-01"), contains("2024-12-31"), anyString());
        verify(messengerMock, timeout(2000)).send(123L, i18n.msg(BotLanguage.RU, "bot.error.internal"));
        assertThat(meterRegistry.get("bot.consume.errors").counter().count()).isEqualTo(1);
    }

    @Test
    void acceptedExportCancellationClearsTheSelectedChatAndDate() {
        beginDateRange();
        when(jobProducerMock.currentExportReservation(123L)).thenReturn("previous_export");
        when(jobProducerMock.requestCancelIfCurrent(123L, "previous_export")).thenReturn(
                new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false));

        bot.consume(createTextMessageUpdate(123L, "/cancel"));
        finishDateRange();

        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    private void beginDateRange() {
        bot.consume(createTextMessageUpdate(123L, "@date_range_chat"));
        bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
        bot.consume(createTextMessageUpdate(123L, "01.01.2024"));
    }

    private void finishDateRange() {
        bot.consume(createTextMessageUpdate(123L, "31.12.2024"));
    }

    private ExportBot buildBot(String miniAppUrl) {
        BotKeyboards keyboards = new BotKeyboards(i18n);
        sessionRegistry = new BotSessionRegistry();
        QueueDisplayBuilder qdBuilder = new QueueDisplayBuilder(i18n);

        ExportBotCommandHandler cmdHandler = new ExportBotCommandHandler(
                jobProducerMock, messengerMock, i18n, keyboards,
                sessionRegistry, userUpserterMock, qdBuilder);

        ExportBotCallbackHandler cbHandler = new ExportBotCallbackHandler(
                jobProducerMock, messengerMock, i18n, keyboards,
                sessionRegistry, userUpserterMock, subscriptionServiceMock, cmdHandler, mock(com.tcleaner.dashboard.service.FeedbackService.class));

        @SuppressWarnings("unchecked")
        ObjectProvider<StatsStreamPublisher> noPublisher = mock(ObjectProvider.class);
        when(noPublisher.getIfAvailable()).thenReturn(null);

        var exportBot = new ExportBot("token", miniAppUrl, messengerMock, i18n,
                noPublisher, meterRegistry, securityGateMock,
                cmdHandler, cbHandler);
        org.springframework.test.util.ReflectionTestUtils.setField(exportBot, "botUsername", "fixture_bot");
        return exportBot;
    }

    private static ReloadableResourceBundleMessageSource newTestMessageSource() {
        ReloadableResourceBundleMessageSource src = new ReloadableResourceBundleMessageSource();
        src.setBasename("classpath:bot_messages");
        src.setDefaultEncoding(StandardCharsets.UTF_8.name());
        src.setFallbackToSystemLocale(false);
        src.setDefaultLocale(Locale.ENGLISH);
        return src;
    }

    private static ChatFullInfo chatInfo(String type, String username, String title) {
        return ChatFullInfo.builder()
                .id(-100123L)
                .type(type)
                .userName(username)
                .title(title)
                .build();
    }

    private static String stripAt(String identifier) {
        if (identifier == null) {
            return "";
        }
        return identifier.startsWith("@") ? identifier.substring(1) : identifier;
    }

    @Test
    @DisplayName("При старте регистрируются slash-команды для default + всех локалей")
    void testRegistersSlashCommandsOnStartup() {
        bot.registerBotCommands();
        verify(messengerMock, atLeast(11)).setMyCommands(any(), any());
    }

    @Test
    @DisplayName("setMyCommands для PT_BR использует 2-буквенный ISO 639-1 (\"pt\"), а не \"pt-BR\"")
    void testPtBrUsesTwoLetterLanguageCodeForTelegramApi() {
        bot.registerBotCommands();
        verify(messengerMock).setMyCommands(any(), eq("pt"));
        verify(messengerMock, never()).setMyCommands(any(), eq("pt-BR"));
    }

    @Test
    void shutdownFinishesWhenThereAreNoAdmittedUpdates() {
        bot.drainOnShutdown();
        bot.consume(createTextMessageUpdate(123L, "/start"));
        verify(messengerMock, never()).sendWithKeyboard(anyLong(), anyString(), any());
    }

    @Test
    void latePollingBatchAfterShutdownIsNotAcknowledged() {
        bot.drainOnShutdown();
        bot.consume(List.of(createTextMessageUpdate(123L, "/start")));
        assertThat(bot.nextUpdatesRequest(0).getOffset()).isEqualTo(1);
        verify(securityGateMock, never()).isBlocked(anyLong());
    }

    @Test
    void incompleteTelegramUpdatesCannotReachTheExportOrCancelFlows() {
        var anonymous = createCallbackUpdate(123L, BotKeyboards.NEW_EXPORT);
        anonymous.getCallbackQuery().setFrom(null);
        bot.consume(anonymous);
        verify(securityGateMock, never()).isBlocked(anyLong());
        var missingChat = createTextMessageUpdate(123L, "@sample_chat");
        missingChat.getMessage().setChat(null);
        bot.consume(missingChat);
        var cancel = createTextMessageUpdate(123L, "/cancel");
        cancel.getMessage().setChat(null);
        bot.consume(cancel);
        verify(securityGateMock).isBlocked(123L);
        verify(messengerMock, never()).getChatInfo(anyString());
        verify(jobProducerMock, never()).getActiveExport(anyLong());
    }

    @Test
    void callbackWithoutDataCanBeAcknowledgedWithoutStartingAnAnalysis() {
        var update = createCallbackUpdate(123L, "game");
        update.getCallbackQuery().setData(null);
        update.getCallbackQuery().setMessage(null);
        bot.consume(update);
        verify(messengerMock).answerCallback("cb_game");
        verify(securityGateMock, never()).isAiFlooded(anyLong());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ai:export:fixture", "ai:offer:fixture", "ai:add"})
    void openingANewAiDialogLeavesDateEntry(String action) {
        beginDateRange();
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.callback(any(), any(), any())).thenReturn(true);

        bot.consume(createCallbackUpdate(123L, action));

        verify(ai).callback(any(), any(), any());
        assertThat(sessionRegistry.get(123L).getState()).isEqualTo(UserSession.State.IDLE);
    }

    @Test
    void feedbackClosesAiInputButStaleSubscriptionAndUnrelatedButtonsDoNot() {
        var ai = mock(BotAiFlow.class);
        var subscriptions = mock(BotSubscriptionCommands.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", subscriptions);
        when(subscriptions.handleCallback(any())).thenReturn(true, false);
        bot.consume(createCallbackUpdate(123L, "subs:old:delete:yes"));
        bot.consume(createCallbackUpdate(123L, "unknown"));
        verify(ai, never()).clearCancelledFlow(anyLong());

        bot.consume(createCallbackUpdate(123L, BotKeyboards.FEEDBACK));

        verify(ai).clearCancelledFlow(123L);
        verify(ai, never()).stopAnalysis(anyLong());
    }

    @Test
    void dashboardMenuIsRegisteredOnlyForAdminChat() {
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "dashboardAdmin", 42L);
        bot.registerBotCommands();
        verify(messengerMock).resetChatMenuButton();
        verify(messengerMock).setAdminChatMenuButton(42L, "https://test.example.com/dashboard/mini-app");
    }

    @Test
    void aiCancelIsAllowedThroughItsFloodWindowAndDoesNotSkipOrdinaryCancellation() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.canCancel(123L)).thenReturn(true);
        when(ai.stopAnalysis(123L)).thenReturn(BotAiFlow.CancelNotice.QUEUED);
        when(securityGateMock.isFlooded(123L)).thenReturn(true);
        bot.consume(createTextMessageUpdate(123L, "/cancel"));
        verify(ai).stopAnalysis(123L);
        verify(jobProducerMock).currentExportReservation(123L);
        verify(messengerMock, never()).send(eq(123L), contains("нет актив"));
    }

    @Test
    void aiInputUsesItsOwnRateLimitAndOrdinaryExportStillReachesParser() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.isInteractive(123L)).thenReturn(true);
        when(ai.message(any(), any())).thenReturn(true);
        when(securityGateMock.isAiFlooded(123L)).thenReturn(false, true);
        bot.consume(createTextMessageUpdate(123L, "analyze this"));
        bot.consume(createTextMessageUpdate(123L, "ignored while flooded"));
        verify(ai, org.mockito.Mockito.times(1)).message(any(), any());
        when(ai.isInteractive(123L)).thenReturn(false);
        when(ai.message(any(), any())).thenReturn(false);
        bot.consume(createTextMessageUpdate(123L, "@test_chat"));
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("Чат: @test_chat"), any());
    }

    @Test
    void exportLinkStillReachesExportWizardWhileKeyPromptRequiresReply() {
        var vault = mock(com.tcleaner.ai.AiVault.class);
        var providers = mock(com.tcleaner.ai.AiProviders.class);
        var adapter = mock(com.tcleaner.ai.AiProviders.Adapter.class);
        when(vault.enabled()).thenReturn(true);
        when(vault.seal(any(), anyString())).thenReturn(new byte[]{1, 2});
        when(messengerMock.askSensitiveReply(eq(123L), anyString())).thenReturn(99);
        when(providers.get("openai")).thenReturn(adapter);
        var flow = new BotAiFlow(vault, providers, messengerMock, i18n, userUpserterMock);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", flow);
        try {
            String revision = "00000000-0000-0000-0000-000000000001";
            when(vault.credentials(123L)).thenReturn(List.of(new com.tcleaner.ai.AiVault.Credential("openai", revision, true)));
            when(messengerMock.deleteSensitiveMessage(eq(123L), anyInt())).thenReturn(true);
            bot.consume(createCallbackUpdate(123L, "ai:replace:openai:" + revision));
            var link = createTextMessageUpdate(123L, "https://t.me/test_chat");
            bot.consume(link);
            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Чат: @test_chat"), any());
            verify(messengerMock, never()).deleteSensitiveMessage(123L, 1);

            String fixture = "sk-proj-synthetic_not_a_real_key1234";
            bot.consume(createTextMessageUpdate(123L, fixture));
            verify(vault, never()).seal(any(), anyString());

            var reply = createTextMessageUpdate(123L, fixture);
            var prompt = new Message();
            prompt.setMessageId(99);
            reply.getMessage().setReplyToMessage(prompt);
            bot.consume(reply);
            verify(vault).seal(any(), anyString());
        } finally {
            flow.shutdown();
        }
    }

    @Test
    void openingSubscriptionListLeavesTheManualDateWizard() {
        var commands = mock(BotSubscriptionCommands.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", commands);
        beginDateRange();
        when(commands.handleCallback(any())).thenReturn(true);
        bot.consume(createCallbackUpdate(123L, BotSubscriptionCommands.OPEN));
        bot.consume(createTextMessageUpdate(123L, "@fresh_channel"));
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("@fresh_channel"), any());
    }

    @Test
    void subscriptionButtonsReachTheWizardWithoutConsumingOrdinaryExportLinks() {
        when(subscriptionServiceMock.scheduleAllowance(123L)).thenReturn(ScheduleAllowance.limited(1));
        var chats = mock(com.tcleaner.dashboard.service.ingestion.ChatUpserter.class);
        var chat = com.tcleaner.dashboard.domain.Chat.builder().id(71L).build();
        when(chats.upsert(eq("sample_chat"), eq("@sample_chat"), isNull(), eq("Test Chat"), any()))
                .thenReturn(chat);
        var commands = new BotSubscriptionCommands(subscriptionServiceMock, chats,
                mock(com.tcleaner.dashboard.repository.ChatRepository.class), userUpserterMock,
                new ChatEligibilityService(), messengerMock, i18n, new BotKeyboards(i18n));
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", commands);

        bot.consume(createCallbackUpdate(123L, BotSubscriptionCommands.OPEN));
        verify(messengerMock).sendWithKeyboardGetId(eq(123L), eq("У вас пока нет выгрузок по расписанию.\nАктивные расписания · 0/1"), any());

        bot.consume(createTextMessageUpdate(123L, "/subscribe @sample_chat 24 09:00"));
        verify(messengerMock).sendWithKeyboardGetId(eq(123L),
                contains("Сохранять встроенные ссылки?"), any());
        verify(subscriptionServiceMock, never()).create(anyLong(), anyLong(), anyInt(), anyString(), any(), anyBoolean());

        bot.consume(createTextMessageUpdate(123L, "@sample_chat"));
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("Чат: @sample_chat"), any());
    }

    @Test
    void subscriptionNavigationHasItsOwnFloodBudget() {
        var commands = mock(BotSubscriptionCommands.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", commands);
        when(securityGateMock.isFlooded(123L)).thenReturn(true);
        when(securityGateMock.isSubscriptionFlooded(123L)).thenReturn(false, false, false, false, true);

        for (String action : List.of("period:0", "hour:9", "minute_start:40", "minute:7", "links:on")) {
            bot.consume(createCallbackUpdate(123L, "subs:123:" + action));
        }

        verify(commands, org.mockito.Mockito.times(4)).handleCallback(any());
        verify(securityGateMock, never()).isFlooded(123L);
    }

    @Test
    void outdatedRangeButtonsCannotQueueWorkBeforeAChatWasChosen() {
        for (String action : List.of(ExportBot.CB_LAST_3D, ExportBot.CB_LAST_7D,
                ExportBot.CB_LAST_30D, ExportBot.CB_BACK_TO_DATE_CHOICE)) {
            bot.consume(createCallbackUpdate(123L, action));
        }
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        verify(messengerMock, org.mockito.Mockito.times(4)).sendWithKeyboard(eq(123L),
                eq(i18n.msg(BotLanguage.RU, "bot.start.help")), any(InlineKeyboardMarkup.class));
    }

    @Test
    void missingOrInaccessibleTelegramMessagesDoNotInvokeAiOrQueueExports() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        var missing = createCallbackUpdate(123L, "ai:add");
        missing.getCallbackQuery().setMessage(null);
        bot.consume(missing);
        var inaccessible = createCallbackUpdate(123L, "ai:add");
        inaccessible.getCallbackQuery().setMessage(
                new org.telegram.telegrambots.meta.api.objects.message.InaccessibleMessage(
                        Chat.builder().id(123L).type("private").build(), 12, 0));
        bot.consume(inaccessible);
        var noChat = createCallbackUpdate(123L, "ai:add");
        ((Message) noChat.getCallbackQuery().getMessage()).setChat(null);
        bot.consume(noChat);
        var noSender = createTextMessageUpdate(123L, "@test_chat");
        noSender.getMessage().setFrom(null);
        bot.consume(noSender);

        verify(ai, never()).callback(any(), any(), any());
        verify(ai, never()).message(any(), any());
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @Test
    void ordinaryCancellationStillWorksWhenAiDoesNotOwnTheAction() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        bot.consume(createTextMessageUpdate(123L, "/cancel"));
        verify(ai).canCancel(123L);
        verify(ai).stopAnalysis(123L);
        verify(jobProducerMock).currentExportReservation(123L);
    }

    @Test
    void chatDisplayUsesTitleOrFallsBackToTheRequestedHandle() {
        when(messengerMock.getChatInfo("@title_chat")).thenReturn(chatInfo("supergroup", null, "Fixture title"));
        when(messengerMock.getChatInfo("@bare_chat")).thenReturn(chatInfo("channel", " ", ""));
        when(messengerMock.getChatInfo("@null_title")).thenReturn(chatInfo("channel", null, null));
        var unknown = mock(ChatFullInfo.class);
        when(messengerMock.getChatInfo("@unknown_type")).thenReturn(unknown);

        bot.consume(createTextMessageUpdate(123L, "@title_chat"));
        bot.consume(createTextMessageUpdate(123L, "@bare_chat"));
        bot.consume(createTextMessageUpdate(123L, "@null_title"));
        bot.consume(createTextMessageUpdate(123L, "@unknown_type"));

        verify(messengerMock).sendWithKeyboard(eq(123L), contains("Fixture title"), any());
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("@bare_chat"), any());
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("@null_title"), any());
        verify(messengerMock).sendWithKeyboard(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.error.private_chat_forbidden")), any());
    }

    @Test
    void aLateQueueConflictOrAnExpiredChatSelectionCannotStartAnotherExport() {
        var commands = (ExportBotCommandHandler)
                org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        commands.startExport(123L, 123L, 0, BotWorkAdmission.IMMEDIATE);
        verify(messengerMock).sendWithKeyboard(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.start.help")), any(InlineKeyboardMarkup.class));
        bot.consume(createTextMessageUpdate(123L, "@test_chat"));
        when(jobProducerMock.getActiveExport(123L)).thenReturn("existing-task");
        bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("existing-task"), any());
        verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
    }

    @Test
    void unsuccessfulQueueMessageDeliveryMarksReferenceFinal() {
        var commands = (ExportBotCommandHandler)
                org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        bot.consume(createTextMessageUpdate(123L, "@test_chat"));
        when(messengerMock.sendWithKeyboardGetId(eq(123L), anyString(), any())).thenReturn(0);
        commands.startExport(123L, 123L, 0, BotWorkAdmission.IMMEDIATE);
        verify(jobProducerMock).markQueueMessageRefFinal("export_test_id", true);
        verify(jobProducerMock, never()).storeQueueMsgId(anyString(), anyLong(), anyInt());
    }

    @Test
    void aiCallbacksUsePrivateChatAndSeparateRateLimitWithoutConsumingExportCallbacks() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.callback(any(), any(), any())).thenReturn(true, false);
        when(securityGateMock.isAiFlooded(123L)).thenReturn(false, true, false);
        bot.consume(createCallbackUpdate(123L, "ai:keys"));
        bot.consume(createCallbackUpdate(123L, "ai:add"));
        bot.consume(createCallbackUpdate(123L, -100L, "supergroup", "ai:keys"));
        bot.consume(createCallbackUpdate(123L, ExportBot.CB_SETTINGS_OPEN));
        verify(ai, org.mockito.Mockito.times(2)).callback(any(), any(), any());
        verify(securityGateMock, org.mockito.Mockito.times(3)).isAiFlooded(123L);
        verify(securityGateMock).isFlooded(123L);
    }

    @Test
    void explicitSwitchesCloseTheInputDialogWithoutCancellingAnActiveJob() {
        beginDateRange();
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.callback(any(), any(), any())).thenReturn(true, false);
        bot.consume(createCallbackUpdate(123L, "ai:keys"));
        assertThat(sessionRegistry.get(123L).getState()).isEqualTo(UserSession.State.IDLE);
        bot.consume(createCallbackUpdate(123L, BotKeyboards.NEW_EXPORT));
        verify(ai).clearCancelledFlow(123L);
        verify(ai, never()).stopAnalysis(anyLong());
        verify(jobProducerMock, never()).requestCancelIfCurrent(anyLong(), anyString());
    }

    @Test
    void openingApiKeySettingsDoesNotCancelAnActiveExport() {
        var ai = mock(BotAiFlow.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        when(ai.callback(any(), any(), any())).thenReturn(true);
        when(jobProducerMock.getActiveExport(123L)).thenReturn("export_active");

        bot.consume(createCallbackUpdate(123L, "ai:keys"));

        verify(ai).callback(any(), any(), any());
        verify(jobProducerMock, never()).requestCancelIfCurrent(anyLong(), anyString());
        verify(jobProducerMock, never()).completeCancelRequest(anyLong(), anyString(), any(), anyBoolean());
    }

    @Nested
    @DisplayName("Ввод идентификатора чата")
    class ChatIdentifierInput {

        @Test
        @DisplayName("@username переводит в AWAITING_DATE_CHOICE и показывает inline-меню")
        void testAtUsername() {
            bot.consume(createTextMessageUpdate(123L, "@test_chat"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    contains("Чат: @test_chat"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("@username личного аккаунта отклоняется до меню выбора периода")
        void testPrivateUsernameRejectedBeforeDateChoice() {
            when(messengerMock.getChatInfo("@test_chat"))
                    .thenReturn(chatInfo("private", "test_chat", ""));

            bot.consume(createTextMessageUpdate(123L, "@test_chat"));

            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Приватные чаты"), any());
            verify(messengerMock, never()).sendWithKeyboard(
                    eq(123L),
                    contains("Чат:"),
                    any(InlineKeyboardMarkup.class));
            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        }

        @Test
        @DisplayName("Сбой lookup @username не отклоняет публичный чат до worker")
        void testLookupFailureFallsBackToDateChoice() {
            when(messengerMock.getChatInfo("@test_chat")).thenReturn(null);

            bot.consume(createTextMessageUpdate(123L, "@test_chat"));

            verify(messengerMock, never()).send(eq(123L), contains("Приватные чаты"));
            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    contains("Чат: @test_chat"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("Ссылка t.me показывает inline-меню выбора диапазона")
        void testTmeLink() {
            bot.consume(createTextMessageUpdate(123L, "https://t.me/public_channel"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    contains("@public_channel"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("Числовой ID отклоняется как приватная/личная цель без меню периода")
        void testNumericRejectedAsPrivateTarget() {
            bot.consume(createTextMessageUpdate(123L, "-1001234567890"));

            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Приватные чаты"), any());
            verify(messengerMock, never()).sendWithKeyboard(
                    eq(123L),
                    contains("Чат:"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("Invite-ссылка приватного чата отклоняется без меню периода")
        void testPrivateInviteLinkRejectedBeforeDateChoice() {
            bot.consume(createTextMessageUpdate(123L, "https://t.me/+privateInviteHash"));

            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Приватные чаты"), any());
            verify(messengerMock, never()).sendWithKeyboard(
                    eq(123L),
                    contains("Чат:"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("Username без @ отклоняется")
        void testUsernameWithoutAtRejected() {
            bot.consume(createTextMessageUpdate(123L, "public_channel"));

            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Неверный формат"), any());
        }
    }

    @Nested
    @DisplayName("Wizard выбора диапазона через callback-кнопки")
    class CallbackWizard {

        @Test
        @DisplayName("CB_EXPORT_ALL запускает экспорт всего чата")
        void testExportAll() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).enqueue(123L, 123L, "my_channel", null, null, null, "❌ Отменить экспорт");
            ArgumentCaptor<InlineKeyboardMarkup> keyboard = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
            verify(messengerMock).tryEditMessageWithOutcome(
                    eq(123L), anyInt(), contains("Задача принята"), keyboard.capture());
            assertThat(keyboard.getValue().getKeyboard().get(0).get(0).getCallbackData())
                    .isEqualTo(ExportBot.CB_CANCEL_EXPORT + ":export_test_id");
        }

        @Test
        @DisplayName("Сообщение о принятии задачи содержит имя чата, а не null")
        void testResultShowsChatDisplay() {
            bot.consume(createTextMessageUpdate(123L, "@crypto_hd"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock).tryEditMessageWithOutcome(
                    eq(123L), anyInt(), contains("@crypto_hd"), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_DATE_RANGE переводит в AWAITING_FROM_DATE")
        void testDateRange() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));

            verify(messengerMock).editMessage(
                    eq(123L), anyInt(), contains("начальную дату"), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_FROM_START → ввод конечной даты")
        void testFromStart() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_FROM_START));

            verify(messengerMock).editMessage(
                    eq(123L), anyInt(), contains("конечную дату"), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("CB_TO_TODAY запускает экспорт с fromDate, toDate=null")
        void testToToday() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
            bot.consume(createTextMessageUpdate(123L, "01.01.2024"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_TO_TODAY));

            verify(jobProducerMock).enqueue(
                    eq(123L), eq(123L), eq("my_channel"), isNull(), contains("2024-01-01"), isNull(),
                    eq("❌ Отменить экспорт"));
        }

        @Test
        @DisplayName("CB_CANCEL_EXPORT с taskId отменяет только связанную активную задачу")
        void testCancelCallback() {
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_test_id"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));

            bot.consume(createCallbackUpdate(123L, ExportBot.CB_CANCEL_EXPORT + ":export_test_id"));

            verify(jobProducerMock).requestCancelIfCurrent(123L, "export_test_id");
            verify(jobProducerMock).completeCancelRequest(eq(123L), eq("export_test_id"), any(), eq(true));
            verify(jobProducerMock, never()).getActiveExport(123L);
            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(messengerMock).editMessageWithoutKeyboard(
                    eq(123L), anyInt(), contains("Запрос на отмену"));
        }

        @Test
        @DisplayName("Устаревший cancel без taskId не отменяет текущий экспорт")
        void staleCancelCallbackWithoutTaskIdIgnored() {
            when(jobProducerMock.getActiveExport(123L)).thenReturn("export_test_id");

            bot.consume(createCallbackUpdate(123L, ExportBot.CB_CANCEL_EXPORT));

            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(jobProducerMock, never()).cancelExportIfCurrent(anyLong(), anyString());
        }

        @Test
        @DisplayName("Cancel с чужим/старым taskId не отменяет активный экспорт")
        void staleCancelCallbackWrongTaskIdIgnored() {
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_old_id"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.NOT_ACTIVE, false));

            bot.consume(createCallbackUpdate(123L, ExportBot.CB_CANCEL_EXPORT + ":export_old_id"));

            verify(jobProducerMock).requestCancelIfCurrent(123L, "export_old_id");
            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(messengerMock).send(eq(123L), contains("активн"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(eq(123L), anyInt(), anyString());
        }

        @Test
        @DisplayName("Callback из группы игнорируется (как сообщения)")
        void groupCallbackIgnored() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, -100999888777L, "supergroup", ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
            verify(messengerMock).answerCallback(anyString());
        }

        @Test
        @DisplayName("Устаревшая date-range кнопка при IDLE не двигает wizard")
        void staleDateRangeCallbackIgnoredWhenIdle() {
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));

            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
            verify(messengerMock).sendWithKeyboard(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.start.help")), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("Callback без message: answerCallback и выход (private gate)")
        void callbackWithoutMessageAnswered() {
            Update update = new Update();
            update.setUpdateId(9);
            CallbackQuery cb = new CallbackQuery();
            cb.setId("cb_nomsg");
            cb.setFrom(User.builder().id(123L).firstName("T").isBot(false).build());
            cb.setData(ExportBot.CB_EXPORT_ALL);
            update.setCallbackQuery(cb);

            bot.consume(update);

            verify(messengerMock).answerCallback("cb_nomsg");
            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        }

        @Test
        @DisplayName("Private callback по-прежнему обрабатывается")
        void privateCallbackStillProcessed() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));
            verify(jobProducerMock).enqueue(123L, 123L, "my_channel", null, null, null, "❌ Отменить экспорт");
        }
    }

    @Nested
    @DisplayName("Ручной ввод дат (после CB_DATE_RANGE)")
    class ManualDateInput {

        @Test
        @DisplayName("Полный flow: @chan → CB_DATE_RANGE → 01.01.2024 → 31.12.2024 → enqueue")
        void testManualDateFlow() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
            bot.consume(createTextMessageUpdate(123L, "01.01.2024"));
            bot.consume(createTextMessageUpdate(123L, "31.12.2024"));

            verify(jobProducerMock).enqueue(
                    eq(123L), eq(123L), eq("my_channel"),
                    isNull(), contains("2024-01-01"), contains("2024-12-31"), eq("❌ Отменить экспорт"));
        }

        @Test
        @DisplayName("Неверный формат начальной даты отклоняется")
        void testInvalidFromDate() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
            bot.consume(createTextMessageUpdate(123L, "2024-01-01"));

            verify(messengerMock).sendWithKeyboard(eq(123L),
                    contains(i18n.msg(BotLanguage.RU, "bot.error.invalid_date_format")), any());
        }

        @Test
        @DisplayName("Неверный формат конечной даты отклоняется")
        void testInvalidToDate() {
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
            bot.consume(createTextMessageUpdate(123L, "01.01.2024"));
            bot.consume(createTextMessageUpdate(123L, "31-12-2024"));

            verify(messengerMock).sendWithKeyboard(eq(123L),
                    contains(i18n.msg(BotLanguage.RU, "bot.error.invalid_date_format")), any());
        }
    }

    @Nested
    @DisplayName("Команды управления и сессии")
    class CommandsAndSessions {

        @Test
        @DisplayName("/start у юзера с выбранным ru отправляет русский HELP")
        void testStartSendsHelpText() {
            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    eq(i18n.msg(BotLanguage.RU, "bot.start.help")),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("/cancel отменяет активный экспорт")
        void testCancelActive() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_xyz");
            when(jobProducerMock.isQueueMessageRefFinal("export_xyz")).thenReturn(true);
            when(jobProducerMock.storeQueueMsgId("export_xyz", 123L, 43)).thenReturn(true);
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_xyz"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(jobProducerMock).requestCancelIfCurrent(123L, "export_xyz");
            verify(jobProducerMock).completeCancelRequest(eq(123L), eq("export_xyz"), any(), eq(false));
            verify(jobProducerMock, never()).cancelExport(123L);
            verify(messengerMock, timeout(2000)).sendGetId(eq(123L), contains("Запрос на отмену"));
            verify(messengerMock, never()).sendGetId(eq(123L), contains("отменён"));
            verify(jobProducerMock, timeout(2000)).storeQueueMsgId("export_xyz", 123L, 43);
        }

        @Test
        @DisplayName("/cancel во время отправки не сообщает об отмене")
        void testCancelTooLateWhileSending() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_sending");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_sending"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.TOO_LATE, false));

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).sendGetId(eq(123L), contains("результата уже началась"));
            verify(messengerMock, never()).sendGetId(eq(123L), contains("Запрос на отмену"));
            verify(jobProducerMock, never()).completeCancelRequest(anyLong(), anyString(), any(), anyBoolean());
        }

        @Test
        @DisplayName("/cancel со старой активной отметкой сообщает, что задачи уже нет")
        void testCancelNoLongerActiveTask() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_stale");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_stale"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.NOT_ACTIVE, false));

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).sendGetId(123L, "❌ Нет активного экспорта.");
            verify(jobProducerMock, never()).completeCancelRequest(anyLong(), anyString(), any(), anyBoolean());
            verify(jobProducerMock, never()).isJobCompleted(anyString());
        }

        @Test
        @DisplayName("/cancel подтверждает отмену очереди только после terminal marker")
        void testQueuedCancelShowsTerminalStateAfterCompletion() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_queued");
            when(jobProducerMock.getQueueMessageRef("export_queued"))
                    .thenReturn(new ExportJobProducer.QueueMessageRef(123L, 77));
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_queued"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, true));
            when(jobProducerMock.isJobCancelled("export_queued")).thenReturn(true);

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).tryEditMessageWithoutKeyboardWithOutcome(123L, 77, "✅ Экспорт export_queued отменён.");
            InOrder order = inOrder(jobProducerMock, messengerMock);
            order.verify(jobProducerMock).requestCancelIfCurrent(123L, "export_queued");
            order.verify(jobProducerMock).completeCancelRequest(eq(123L), eq("export_queued"), any(), eq(false));
            order.verify(jobProducerMock).isJobCancelled("export_queued");
            order.verify(messengerMock).tryEditMessageWithoutKeyboardWithOutcome(123L, 77, "✅ Экспорт export_queued отменён.");
        }

        @Test
        @DisplayName("/cancel сообщает об отмене, если worker уже зафиксировал её")
        void testCancelObservesWorkerFinalizedBeforeResponse() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_already_stopped");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_already_stopped"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));
            when(jobProducerMock.isJobCancelled("export_already_stopped")).thenReturn(true);

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).sendGetId(eq(123L), contains("✅ Экспорт export_already_stopped отменён."));
            verify(messengerMock, never()).sendGetId(eq(123L), contains("Запрос на отмену"));
            verify(jobProducerMock).completeCancelRequest(
                    eq(123L), eq("export_already_stopped"), any(), eq(false));
        }

        @Test
        @DisplayName("/cancel обновляет fallback сообщение после немедленной остановки очереди")
        void testQueuedCancelUpdatesFallbackMessageAfterCompletion() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_queued_fallback");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_queued_fallback"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, true));
            when(jobProducerMock.isJobCancelled("export_queued_fallback")).thenReturn(false, true);

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).sendGetId(123L,
                    "⏳ Запрос на отмену экспорта export_queued_fallback принят. Подтвержу, когда он остановится.");
            verify(jobProducerMock).completeCancelRequest(
                    eq(123L), eq("export_queued_fallback"), any(), eq(false));
            verify(messengerMock, timeout(2000)).editMessageWithoutKeyboard(123L, 43,
                    "✅ Экспорт export_queued_fallback отменён.");
        }

        @Test
        @DisplayName("/cancel не считает задачу отменённой, если terminal message не создан")
        void testQueuedCancelDoesNotClaimSuccessWithoutMessageId() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_queued_no_message");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_queued_no_message"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, true));
            when(jobProducerMock.isJobCancelled("export_queued_no_message")).thenReturn(false, true);
            when(messengerMock.sendGetId(eq(123L), anyString())).thenReturn(0);

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(messengerMock, timeout(2000)).sendGetId(eq(123L), contains("Запрос на отмену"));
            verify(messengerMock, never()).editMessageWithoutKeyboard(anyLong(), anyInt(), contains("отменён"));
            verify(jobProducerMock).completeCancelRequest(
                    eq(123L), eq("export_queued_no_message"), any(), eq(false));
        }

        @Test
        @DisplayName("/cancel помечает отсутствующую ссылку финальной, если запись не удалась")
        void testQueuedCancelStillFinalizesWhenFallbackReferenceCannotBeStored() {
            when(jobProducerMock.currentExportReservation(123L)).thenReturn("export_queued_store_failure");
            when(jobProducerMock.requestCancelIfCurrent(123L, "export_queued_store_failure"))
                    .thenReturn(new ExportJobProducer.CancelRequestResult(
                            ExportJobProducer.CancelStatus.REQUESTED, false));
            when(messengerMock.sendGetId(eq(123L), anyString())).thenReturn(88);
            when(jobProducerMock.isQueueMessageRefFinal("export_queued_store_failure")).thenReturn(true);
            when(jobProducerMock.storeQueueMsgId("export_queued_store_failure", 123L, 88))
                    .thenReturn(false);
            when(jobProducerMock.isJobCancelled("export_queued_store_failure")).thenReturn(false, true);

            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(jobProducerMock).completeCancelRequest(
                    eq(123L), eq("export_queued_store_failure"), any(), eq(false));
            verify(messengerMock, timeout(2000)).editMessageWithoutKeyboard(123L, 88,
                    "✅ Экспорт export_queued_store_failure отменён.");
        }

        @Test
        @DisplayName("/cancel без активного экспорта — сообщение об отсутствии")
        void testCancelNoActive() {
            bot.consume(createTextMessageUpdate(123L, "/cancel"));

            verify(jobProducerMock, never()).cancelExport(anyLong());
            verify(messengerMock, timeout(2000)).send(eq(123L), contains("Нет активного экспорта"));
        }

        @Test
        @DisplayName("Дублирующий экспорт блокируется на этапе identifier")
        void testDuplicateBlocked() {
            when(jobProducerMock.getActiveExport(123L)).thenReturn("export_existing");

            bot.consume(createTextMessageUpdate(123L, "@my_channel"));

            verify(messengerMock).sendWithKeyboard(eq(123L), contains("уже есть активный экспорт"), any());
            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        }

        @Test
        @DisplayName("Сообщение из группы игнорируется")
        void testGroupMessageIgnored() {
            Update update = new Update();
            update.setUpdateId(1);
            Message message = new Message();
            message.setMessageId(1);
            message.setText("test");
            Chat chat = Chat.builder().id(123L).type("group").build();
            message.setChat(chat);
            User user = User.builder().id(456L).firstName("Test").isBot(false).build();
            message.setFrom(user);
            update.setMessage(message);

            bot.consume(update);

            verify(messengerMock, never()).send(anyLong(), any());
            verify(messengerMock, never()).sendWithKeyboard(anyLong(), any(), any());
        }

        @Test
        @DisplayName("Успешный экспорт сохраняет queue msg id для progress-трекинга")
        void testStoreQueueMsgId() {
            when(jobProducerMock.storeQueueMsgId(eq("export_test_id"), eq(123L), anyInt()))
                    .thenReturn(true);
            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).getUserQueuePosition("export_test_id");
            verify(jobProducerMock, never()).getQueueLength();
            verify(jobProducerMock, atLeast(1))
                    .storeQueueMsgId(eq("export_test_id"), eq(123L), anyInt());
        }

        @Test
        @DisplayName("Неудачная запись ссылки на стартовое сообщение помечается окончательной")
        void initialQueueMessageStoreFailureMarksRefFinal() {
            when(jobProducerMock.storeQueueMsgId(eq("export_test_id"), eq(123L), anyInt()))
                    .thenReturn(false);

            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).markQueueMessageRefFinal("export_test_id", true);
        }

        @Test
        @DisplayName("Неотправленное стартовое сообщение закрывает попытку получить ссылку")
        void missingInitialQueueMessageIdIsMarkedFinal() {
            when(messengerMock.sendWithKeyboardGetId(anyLong(), anyString(), any())).thenReturn(0);

            bot.consume(createTextMessageUpdate(123L, "@my_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).markQueueMessageRefFinal("export_test_id", true);
        }
    }

    @Nested
    @DisplayName("Выбор языка (/start, /settings, lang:*)")
    class LanguageSelection {

        @Test
        void firstCancelCanStillStopWorkAndOtherwisePromptsForLanguage() {
            when(userUpserterMock.getLanguage(123L)).thenReturn(Optional.empty());
            bot.consume(createTextMessageUpdate(123L, "/cancel"));
            verify(jobProducerMock).currentExportReservation(123L);
            verify(messengerMock, timeout(2000)).sendWithKeyboard(eq(123L),
                    contains("Please choose your language"), any());
        }

        @Test
        void firstContactDoesNotLeaveAPastedCredentialInTheChat() {
            when(userUpserterMock.getLanguage(123L)).thenReturn(Optional.empty());
            bot.consume(createTextMessageUpdate(123L, "sk-" + "test123".repeat(5)));
            verify(messengerMock).deleteSensitiveMessage(123L, 1);
            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Please choose your language"), any());
            verify(messengerMock, never()).getChatInfo(anyString());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
                "@telegram", "/settings", "/start@fixture_bot welcome", "/feedback", "/subscriptions"
        })
        void firstInputRequiresAnExplicitLanguageEvenWithTelegramLocale(String text) {
            when(userUpserterMock.getLanguage(123L)).thenReturn(Optional.empty());
            var update = createTextMessageUpdate(123L, text);
            update.getMessage().getFrom().setLanguageCode("ru");
            bot.consume(update);

            var keyboard = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Please choose your language"), keyboard.capture());
            assertThat(keyboard.getValue().getKeyboard().stream().flatMap(List::stream)
                    .map(button -> button.getCallbackData()).toList())
                    .containsExactlyInAnyOrderElementsOf(BotLanguage.allActive().stream()
                            .map(lang -> ExportBot.CB_LANG_PREFIX + lang.getCode()).toList());
            verify(userUpserterMock, never()).setLanguage(anyLong(), anyString());
            verify(messengerMock, never()).getChatInfo(anyString());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {"settings:open", "ai:keys", "subs:open"})
        void oldButtonsCannotBypassMandatoryLanguage(String action) {
            when(userUpserterMock.getLanguage(123L)).thenReturn(Optional.of("unknown"));
            var ai = mock(BotAiFlow.class);
            var subscriptions = mock(BotSubscriptionCommands.class);
            org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
            org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", subscriptions);

            bot.consume(createCallbackUpdate(123L, action));

            verify(messengerMock).answerCallback("cb_" + action);
            verify(messengerMock).sendWithKeyboard(eq(123L), contains("Please choose your language"), any());
            verify(ai, never()).callback(any(), any(), any());
            verify(subscriptions, never()).handleCallback(any());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(BotLanguage.class)
        void helpUsesARealPublicChannelWithoutAnInventedTopic(BotLanguage language) {
            String help = i18n.msg(language, "bot.start.help");
            assertThat(help).contains("TXT", "@telegram", "https://t.me/telegram").doesNotContain("30");
            assertThat(i18n.msg(language, "bot.prompt.target")).contains("@telegram", "https://t.me/telegram");
            assertThat(i18n.msg(language, "bot.error.private_chat_forbidden")).contains("t.me/c/", "@telegram");
            assertThat(i18n.msg(language, "bot.error.invalid_format")).contains("@telegram");
            assertThat(help + i18n.msg(language, "bot.prompt.target"))
                    .doesNotContain("rlod_tg", "/123", "форума", "forum", "论坛");
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
                "t.me/c/12345/1/99", "t.me/+Private", "t.me/joinchat/Private",
                "Из чата https://t.me/c/12345/543/777?single", "tg://join?invite=Private",
                "tg://user?id=12345", "https://t.me/+1234567890", "t.me/c/123/9?single"
        })
        void privateTargetsExplainHowToContinueWithoutResolvingThem(String target) {
            bot.consume(createTextMessageUpdate(123L, target));

            verify(messengerMock).sendWithKeyboard(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.error.private_chat_forbidden")), any());
            verify(messengerMock, never()).getChatInfo(anyString());
            verify(messengerMock, never()).sendWithKeyboard(anyLong(), contains("Чат:"), any());
        }


        @Test
        @DisplayName("/start без выбранного языка → клавиатура выбора, не HELP")
        void startWithoutLanguageShowsChooser() {
            when(userUpserterMock.getLanguage(anyLong())).thenReturn(Optional.empty());
            when(userUpserterMock.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    contains("Please choose your language"),
                    any(InlineKeyboardMarkup.class));
            verify(messengerMock, never()).send(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.start.help")));
        }

        @Test
        @DisplayName("callback lang:fa сохраняет fa и показывает фарси HELP")
        void callbackPersistsLanguageAndShowsHelp() {
            when(userUpserterMock.getLanguage(anyLong())).thenReturn(Optional.empty());
            when(userUpserterMock.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
            bot.consume(createTextMessageUpdate(123L, "/start"));

            bot.consume(createCallbackUpdate(123L, ExportBot.CB_LANG_PREFIX + "fa"));

            verify(userUpserterMock).setLanguage(eq(123L), eq("fa"));
            verify(messengerMock).editMessage(
                    eq(123L), anyInt(), anyString(), any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("callback lang:<невалидный> игнорируется, язык не сохраняется")
        void invalidLanguageCodeIgnored() {
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_LANG_PREFIX + "xx"));

            verify(userUpserterMock, never()).setLanguage(anyLong(), anyString());
        }

        @Test
        @DisplayName("/settings отправляет меню настроек с кнопкой смены языка")
        void settingsShowsMenu() {
            bot.consume(createTextMessageUpdate(123L, "/settings"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    contains("Настройки"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("callback settings:language → клавиатура выбора языка (editMessage)")
        void settingsLanguageCallbackShowsChooser() {
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_SETTINGS_LANGUAGE));

            verify(messengerMock).editMessage(
                    eq(123L), anyInt(),
                    contains("Выберите язык"),
                    any(InlineKeyboardMarkup.class));
        }

        @Test
        @DisplayName("/start у юзера с en отправляет английский HELP")
        void startWithEnSendsEnglishHelp() {
            when(userUpserterMock.getLanguage(anyLong())).thenReturn(Optional.of("en"));
            when(userUpserterMock.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock).sendWithKeyboard(
                    eq(123L),
                    eq(i18n.msg(BotLanguage.EN, "bot.start.help")),
                    any(InlineKeyboardMarkup.class));
        }
    }

    @Nested
    @DisplayName("Парсинг topic ID из ссылок")
    class TopicIdParsing {

        @Test
        @DisplayName("t.me/channel/12345 — extractUsername возвращает channel")
        void testTmeLinkWithTopicUsername() {
            assertThat(BotInputParser.extractUsername("https://t.me/public_channel/12345"))
                    .isEqualTo("public_channel");
        }

        @Test
        @DisplayName("t.me/channel/12345 — extractTopicId возвращает 12345")
        void testTmeLinkWithTopicId() {
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel/12345"))
                    .isEqualTo(12345);
        }

        @Test
        @DisplayName("t.me/channel (без топика) — extractTopicId возвращает null")
        void testTmeLinkWithoutTopicId() {
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel"))
                    .isNull();
        }

        @Test
        @DisplayName("@username — extractTopicId возвращает null")
        void testAtUsernameTopicIdNull() {
            assertThat(BotInputParser.extractTopicId("@test_chat")).isNull();
        }

        @Test
        @DisplayName("t.me/channel/0 — невалидный topic_id, extractTopicId возвращает null")
        void testZeroTopicId() {
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel/0"))
                    .isNull();
        }

        @Test
        @DisplayName("t.me/channel/abc — нечисловой topic, extractUsername извлекает channel, topicId null")
        void testNonNumericTopicIgnored() {
            assertThat(BotInputParser.extractUsername("https://t.me/public_channel/abc"))
                    .isEqualTo("public_channel");
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel/abc"))
                    .isNull();
        }

        @Test
        @DisplayName("t.me/channel/1 — topic_id=1 (General topic) валиден")
        void testTopicIdOne() {
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel/1"))
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("t.me/channel/148220 — реальный topic_id парсится")
        void testRealTopicId() {
            assertThat(BotInputParser.extractTopicId("https://t.me/strbypass/148220"))
                    .isEqualTo(148220);
            assertThat(BotInputParser.extractUsername("https://t.me/strbypass/148220"))
                    .isEqualTo("strbypass");
        }

        @Test
        @DisplayName("t.me/channel/99999999999 — overflow Integer, extractTopicId возвращает null")
        void testOverflowTopicId() {
            assertThat(BotInputParser.extractTopicId("https://t.me/public_channel/99999999999"))
                    .isNull();
        }
    }

    @Nested
    @DisplayName("Topic ID в потоке экспорта")
    class TopicIdExportFlow {

        @Test
        @DisplayName("Ссылка с топиком — topicId=148220 передаётся в enqueue")
        void testTopicLinkStoresTopicId() {
            bot.consume(createTextMessageUpdate(123L, "https://t.me/public_channel/148220"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).enqueue(eq(123L), eq(123L), eq("public_channel"),
                    eq(148220), isNull(), isNull(), eq("❌ Отменить экспорт"));
        }

        @Test
        @DisplayName("Ссылка без топика — topicId=null передаётся в enqueue")
        void testNoTopicLinkNullTopicId() {
            bot.consume(createTextMessageUpdate(123L, "https://t.me/public_channel"));
            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(jobProducerMock).enqueue(eq(123L), eq(123L), eq("public_channel"),
                    isNull(), isNull(), isNull(), eq("❌ Отменить экспорт"));
        }
    }

    @Test
    void startSubscriptionsAndBackRestoreTheSameMainMenuWhenSalesArePaused() {
        var passes = mock(RecapPasses.class);
        when(passes.recurringEnabled()).thenReturn(true);
        var handler = org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        var keyboards = org.springframework.test.util.ReflectionTestUtils.getField(handler, "keyboards");
        org.springframework.test.util.ReflectionTestUtils.setField(keyboards, "passes", passes);
        var stars = new BotStars(null, passes, i18n, userUpserterMock, messengerMock, null, mock(RecapSubscriptions.class));
        var vault = mock(com.tcleaner.ai.AiVault.class);
        when(vault.enabled()).thenReturn(true);
        var flow = new BotAiFlow(vault, null, messengerMock, i18n, userUpserterMock);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "stars", stars);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", flow);
        var screen = new java.util.concurrent.atomic.AtomicReference<InlineKeyboardMarkup>();
        var title = new java.util.concurrent.atomic.AtomicReference<String>();
        when(messengerMock.sendWithKeyboard(eq(51L), anyString(), any())).thenAnswer(call -> {
            title.set(call.getArgument(1));
            screen.set(call.getArgument(2));
            return 777;
        });
        when(messengerMock.editMessage(eq(51L), eq(777), anyString(), any())).thenAnswer(call -> {
            title.set(call.getArgument(2));
            screen.set(call.getArgument(3));
            return 777;
        });
        java.util.function.Consumer<String> click = label -> {
            var button = screen.get().getKeyboard().stream().flatMap(List::stream)
                    .filter(item -> item.getText().equals(label)).findFirst().orElseThrow();
            var update = createCallbackUpdate(51L, button.getCallbackData());
            var card = (Message) update.getCallbackQuery().getMessage();
            card.setText(title.get());
            card.setReplyMarkup(screen.get());
            bot.consume(update);
        };
        try {
            bot.consume(createTextMessageUpdate(51L, "/start"));
            var home = screen.get();
            assertThat(title.get()).contains("https://t.me/telegram");
            click.accept("⭐ Подписки");
            assertThat(title.get()).isEqualTo("Платные подписки скоро появятся.");
            click.accept("👤 Поддержка");
            assertThat(title.get()).isEqualTo("Пришлите в чат ваше сообщение (до 2000 символов).");
            click.accept("◀️ Назад");
            assertThat(title.get()).isEqualTo("Платные подписки скоро появятся.");
            click.accept("◀️ Назад");
            assertThat(title.get()).isEqualTo(i18n.msg(BotLanguage.RU, "bot.start.help"));
            assertThat(screen.get()).isEqualTo(home);
            // Support can replace a profile on this card with the home keyboard after submission.
            stars.visit(51L, 777, "ai:pass");
            stars.visit(51L, 777, "billing:support");
            click.accept("⭐ Подписки");
            click.accept("◀️ Назад");
            assertThat(screen.get()).isEqualTo(home);
        } finally {
            flow.shutdown();
        }
    }

    @Test
    void supportAcceptsPlainInputOrReplyOnceAndBackCancelsInput() {
        var feedback = mock(FeedbackService.class);
        var handler = org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "feedback", feedback);
        when(feedback.submit(eq(51L), anyString())).thenReturn(FeedbackService.Result.SENT);
        when(messengerMock.editMessage(eq(51L), eq(777), anyString(), any())).thenReturn(777);
        bot.consume(createCallbackUpdate(51L, BotKeyboards.FEEDBACK));
        bot.consume(createTextMessageUpdate(51L, "fixture"));
        verify(feedback).submit(51L, "fixture");
        verify(messengerMock).sendWithKeyboard(eq(51L), eq(i18n.msg(BotLanguage.RU, "bot.feedback.sent")), any());
        bot.consume(createCallbackUpdate(51L, BotKeyboards.FEEDBACK));
        var reply = createTextMessageUpdate(51L, "reply");
        var prompt = new Message();
        prompt.setMessageId(777);
        reply.getMessage().setReplyToMessage(prompt);
        bot.consume(reply);
        bot.consume(reply);
        verify(feedback).submit(51L, "reply");
        bot.consume(createCallbackUpdate(51L, BotKeyboards.FEEDBACK));
        bot.consume(createCallbackUpdate(51L, BotKeyboards.SETTINGS_BACK));
        bot.consume(createTextMessageUpdate(51L, "cancelled"));
        verify(feedback, never()).submit(anyLong(), eq("cancelled"));
        verify(messengerMock, never()).deleteSensitiveMessage(51L, 777);
        verify(messengerMock, never()).askSensitiveReply(eq(51L), anyString());
    }

    @Test
    void privateChatCallbacksAndMessagesMustBelongToTheirSender() {
        var mismatch = createTextMessageUpdate(123L, "@sample_channel");
        mismatch.getMessage().setChat(Chat.builder().id(321L).type("private").build());
        bot.consume(mismatch);
        bot.consume(createCallbackUpdate(123L, 321L, "private", ExportBot.CB_SETTINGS_OPEN));
        verify(messengerMock).answerCallback(anyString());
        verify(messengerMock, never()).getChatInfo(anyString());
        verify(messengerMock, never()).editMessage(eq(321L), anyInt(), anyString(), any());
        verify(messengerMock, never()).sendWithKeyboard(eq(321L), anyString(), any());
    }

    @Test
    void compactWizardOnlyRetiresDedicatedInputs() {
        when(messengerMock.deleteSensitiveMessage(123L, 1)).thenReturn(true);
        when(messengerMock.editMessage(eq(123L), eq(777), anyString(), any())).thenReturn(777);
        bot.consume(createCallbackUpdate(123L, BotKeyboards.NEW_EXPORT));
        bot.consume(createTextMessageUpdate(123L, "https://t.me/c/123/45"));
        bot.consume(createTextMessageUpdate(123L, "@sample_channel"));
        bot.consume(createCallbackUpdate(123L, ExportBot.CB_DATE_RANGE));
        bot.consume(createTextMessageUpdate(123L, "01.06.2025"));
        bot.consume(createTextMessageUpdate(123L, "31.05.2025"));
        verify(messengerMock, org.mockito.Mockito.times(4)).deleteSensitiveMessage(123L, 1);
        var note = createTextMessageUpdate(123L, "keep my note");
        note.getMessage().setMessageId(2);
        bot.consume(note);
        verify(messengerMock, never()).deleteSensitiveMessage(123L, 2);
    }

    @Test
    void retainedMessagesAlwaysGetANewPanelEvenIfDeletionWasAttempted() {
        when(messengerMock.editMessage(eq(123L), eq(777), anyString(), any())).thenReturn(777);
        when(messengerMock.sendWithKeyboard(eq(123L), anyString(), any())).thenReturn(800, 801);
        bot.consume(createCallbackUpdate(123L, BotKeyboards.SETTINGS_BACK));
        bot.consume(createTextMessageUpdate(123L, "https://t.me/c/123/45"));
        bot.consume(createTextMessageUpdate(123L, "@sample_channel"));
        verify(messengerMock).sendWithKeyboard(eq(123L),
                eq(i18n.msg(BotLanguage.RU, "bot.error.private_chat_forbidden")), any());
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("@sample_channel"), any());
        verify(messengerMock, never()).editMessage(eq(123L), eq(800), anyString(), any());
        verify(messengerMock, never()).send(anyLong(), anyString());
    }

    @Test
    void directPrivateLinkWithoutADraftProvidesNavigationAndReusesItsPanel() {
        when(messengerMock.deleteSensitiveMessage(123L, 1)).thenReturn(true);
        when(messengerMock.sendWithKeyboard(eq(123L), anyString(), any())).thenReturn(800);
        bot.consume(createTextMessageUpdate(123L, "https://t.me/+Private"));
        verify(messengerMock).sendWithKeyboard(eq(123L), contains("Приватные чаты"),
                org.mockito.ArgumentMatchers.argThat(k -> k.getKeyboard().stream().flatMap(List::stream)
                        .anyMatch(b -> b.getCallbackData().startsWith(ExportBot.CB_BACK_TO_MAIN + ":"))));
        bot.consume(createTextMessageUpdate(123L, "@sample_channel"));
        verify(messengerMock).editMessage(eq(123L), eq(800), contains("@sample_channel"), any());
    }

    @Test
    void explicitMainMenuAndSubscriptionsEndAnAiPromptButDoNotStopAnalysis() {
        var ai = mock(BotAiFlow.class);
        var subscriptions = mock(BotSubscriptionCommands.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", ai);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", subscriptions);
        bot.consume(createCallbackUpdate(123L, BotKeyboards.SETTINGS_BACK));
        when(subscriptions.handleCallback(any())).thenReturn(true);
        bot.consume(createCallbackUpdate(123L, BotSubscriptionCommands.OPEN));
        when(subscriptions.handle(any())).thenReturn(true);
        bot.consume(createTextMessageUpdate(123L, "/subscriptions"));
        verify(ai, org.mockito.Mockito.times(3)).clearCancelledFlow(123L);
        verify(ai, never()).stopAnalysis(anyLong());
    }

    @Test
    void subscriptionButtonsOpenTheSameScreensAsCommands() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "stars", stars);
        bot.consume(createCallbackUpdate(52L, "billing:terms"));
        bot.consume(createCallbackUpdate(52L, "billing:support"));
        verify(stars).support(52L, "/terms");
        verify(messengerMock).sendWithKeyboard(eq(52L), eq(i18n.msg(BotLanguage.RU, "bot.feedback.reply")), any());
        bot.consume(createCallbackUpdate(52L, "billing:back"));
        verify(messengerMock).deleteSensitiveMessage(52L, 777);
    }

    @Test
    void refundRequestAndPrivateReplyUseBotOnlyOnce() {
        var repository = mock(BotUserRepository.class);
        when(repository.findById(52L)).thenReturn(Optional.of(BotUser.builder().feedbackBlocked(true).build()));
        var cache = new ConcurrentMapCacheManager(com.tcleaner.dashboard.config.CacheConfig.FEEDBACK_RATE_LIMIT);
        var feedback = new FeedbackService(messengerMock, repository, cache, i18n, 999L);
        var handler = org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "feedback", feedback);
        when(messengerMock.trySendWithKeyboard(eq(999L), anyString(), any())).thenReturn(true);
        when(messengerMock.askSensitiveReply(anyLong(), anyString())).thenReturn(71);
        bot.consume(createCallbackUpdate(52L, "billing:reply:51"));
        verify(messengerMock, never()).askSensitiveReply(anyLong(), anyString());
        when(messengerMock.editMessage(eq(52L), eq(777), anyString(), any())).thenReturn(777);
        var refund = createCallbackUpdate(52L, "billing:refund");
        ((Message) refund.getCallbackQuery().getMessage()).setText("Поддержка");
        bot.consume(refund);
        verify(messengerMock).editMessage(eq(52L), eq(777), eq(i18n.msg(BotLanguage.RU, "bot.feedback.reply")), any());
        var prompt = new Message();
        prompt.setMessageId(777);
        var request = createTextMessageUpdate(52L, "fixture refund");
        request.getMessage().setReplyToMessage(prompt);
        bot.consume(request);
        bot.consume(request);
        verify(messengerMock).sendWithKeyboard(eq(52L), eq(i18n.msg(BotLanguage.RU, "bot.feedback.sent")), any());
        var keyboard = org.mockito.ArgumentCaptor.forClass(
                org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messengerMock).trySendWithKeyboard(eq(999L), contains("fixture refund"), keyboard.capture());
        var action = keyboard.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        assertThat(action).isEqualTo("billing:reply:52");
        bot.consume(createCallbackUpdate(999L, action));
        prompt.setMessageId(71);
        var answer = createTextMessageUpdate(999L, "fixture answer");
        answer.getMessage().setReplyToMessage(prompt);
        when(messengerMock.sendSensitive(52L, "fixture answer", null)).thenReturn(false, true);
        bot.consume(answer);
        bot.consume(answer);
        bot.consume(answer);
        verify(messengerMock, org.mockito.Mockito.times(2)).sendSensitive(52L, "fixture answer", null);
    }

    @Test
    void ordinaryBotUserCanSendFeedbackOnceAndModerationStillApplies() {
        var repository = mock(BotUserRepository.class);
        when(repository.findById(52L)).thenReturn(Optional.of(BotUser.builder().feedbackBlocked(true).build()));
        var cache = new ConcurrentMapCacheManager(com.tcleaner.dashboard.config.CacheConfig.FEEDBACK_RATE_LIMIT);
        var feedback = new FeedbackService(messengerMock, repository, cache, i18n, 999L);
        var commandHandler = org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        org.springframework.test.util.ReflectionTestUtils.setField(commandHandler, "feedback", feedback);
        when(messengerMock.trySendWithKeyboard(eq(999L), anyString(), any())).thenReturn(true);

        bot.consume(createTextMessageUpdate(51L, "/feedback Synthetic feedback"));
        bot.consume(createTextMessageUpdate(51L, "/feedback Second message"));
        bot.consume(createTextMessageUpdate(52L, "/feedback Blocked message"));
        when(messengerMock.trySendWithKeyboard(eq(999L), contains("Unavailable Telegram"), any())).thenReturn(false);
        bot.consume(createTextMessageUpdate(53L, "/feedback Unavailable Telegram"));
        bot.consume(createTextMessageUpdate(51L, "/feedback"));
        bot.consume(createTextMessageUpdate(51L, "/feedback " + "x".repeat(2001)));

        verify(messengerMock).trySendWithKeyboard(eq(999L), contains("Synthetic feedback"), any());
        verify(messengerMock, org.mockito.Mockito.times(2)).trySendWithKeyboard(eq(999L), anyString(), any());
        verify(messengerMock).send(51L, i18n.msg(BotLanguage.RU, "bot.feedback.sent"));
        verify(messengerMock).send(51L, i18n.msg(BotLanguage.RU, "bot.feedback.rate_limited"));
        verify(messengerMock).send(52L, i18n.msg(BotLanguage.RU, "bot.feedback.blocked"));
        verify(messengerMock).send(53L, i18n.msg(BotLanguage.RU, "bot.feedback.failed"));
        verify(messengerMock, org.mockito.Mockito.times(2)).send(51L, i18n.msg(BotLanguage.RU, "bot.feedback.usage"));
    }

    // ============ Helpers ============

    private Update createTextMessageUpdate(long userId, String text) {
        Update update = new Update();
        update.setUpdateId(1);
        Message message = new Message();
        message.setMessageId(1);
        message.setText(text);
        Chat chat = Chat.builder().id(userId).type("private").build();
        message.setChat(chat);
        User user = User.builder().id(userId).firstName("Test").isBot(false).build();
        message.setFrom(user);
        update.setMessage(message);
        return update;
    }

    private Update createCallbackUpdate(long userId, String data) {
        return createCallbackUpdate(userId, userId, "private", data);
    }

    private Update createCallbackUpdate(long userId, long messageChatId, String chatType, String data) {
        Update update = new Update();
        update.setUpdateId(2);

        Message callbackMessage = new Message();
        callbackMessage.setMessageId(777);
        Chat chat = Chat.builder().id(messageChatId).type(chatType).build();
        callbackMessage.setChat(chat);

        User user = User.builder().id(userId).firstName("Test").isBot(false).build();

        CallbackQuery cb = new CallbackQuery();
        cb.setId("cb_" + data);
        cb.setFrom(user);
        cb.setData(BotKeyboards.isRangeAction(data) ? sessionRegistry.get(userId).bind(data) : data);
        cb.setMessage(callbackMessage);

        update.setCallbackQuery(cb);
        return update;
    }

    @Nested
    class MiniAppUrlValidation {
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {
                "http://localhost/dashboard", "https://localhost:8080/dashboard",
                "https://127.0.0.1/dashboard", "http://example.com/dashboard",
                "https://0.0.0.0/dashboard", "https:///dashboard", "//example.com/dashboard",
                "not a uri at all", "https://user@example.com/dashboard"
        })
        void invalidUrlDisablesAdminMenuWithoutPreventingStartup(String url) {
            ExportBot candidate = buildBot(url);
            org.springframework.test.util.ReflectionTestUtils.setField(candidate, "dashboardAdmin", 42L);

            candidate.registerBotCommands();

            verify(messengerMock).resetChatMenuButton();
            verify(messengerMock, never()).setAdminChatMenuButton(anyLong(), anyString());
        }
    }

    @Nested
    @DisplayName("BotLanguage enum")
    class BotLanguageTests {

        @Test
        @DisplayName("fromCode резолвит ru/en/fa case-insensitive")
        void fromCodeCaseInsensitive() {
            assertThat(BotLanguage.fromCode("ru")).contains(BotLanguage.RU);
            assertThat(BotLanguage.fromCode("RU")).contains(BotLanguage.RU);
            assertThat(BotLanguage.fromCode("fa")).contains(BotLanguage.FA);
        }

        @Test
        @DisplayName("fromCode принимает pt-BR и pt_BR")
        void fromCodePtBrBothForms() {
            assertThat(BotLanguage.fromCode("pt-BR")).contains(BotLanguage.PT_BR);
            assertThat(BotLanguage.fromCode("pt_BR")).contains(BotLanguage.PT_BR);
        }

        @Test
        @DisplayName("fromCode невалидный → пусто")
        void fromCodeInvalid() {
            assertThat(BotLanguage.fromCode("xx")).isEmpty();
            assertThat(BotLanguage.fromCode("")).isEmpty();
            assertThat(BotLanguage.fromCode(null)).isEmpty();
        }

        @Test
        @DisplayName("RTL флаг установлен для fa и ar")
        void rtlFlag() {
            assertThat(BotLanguage.FA.isRtl()).isTrue();
            assertThat(BotLanguage.AR.isRtl()).isTrue();
            assertThat(BotLanguage.RU.isRtl()).isFalse();
            assertThat(BotLanguage.EN.isRtl()).isFalse();
        }

        @Test
        @DisplayName("allActive содержит ровно 10 языков")
        void allActiveCount() {
            assertThat(BotLanguage.allActive()).hasSize(10);
        }
    }

    @Nested
    @DisplayName("BotI18n")
    class BotI18nTests {
        @Test
        void paidUnitsMatchAcrossSubscriptionScreens() {
            for (String key : List.of("sub_title", "sub_plan_row", "sub_consent", "sub_invoice",
                    "sub_refresh", "sub_overview", "paid_exhausted", "confirm_cost")) {
                assertThat(i18n.msg(BotLanguage.ZH, "bot.ai." + key)).contains("代币");
                assertThat(i18n.msg(BotLanguage.TR, "bot.ai." + key)).containsIgnoringCase("jeton");
            }
        }


        @Test
        @DisplayName("msg резолвит ключ в ru локали")
        void msgResolvesRu() {
            String result = i18n.msg(BotLanguage.RU, "bot.cancel.no_active");
            assertThat(result).contains("Нет активного экспорта");
        }

        @Test
        @DisplayName("msg резолвит ключ в en локали")
        void msgResolvesEn() {
            String result = i18n.msg(BotLanguage.EN, "bot.cancel.no_active");
            assertThat(result).contains("No active export");
        }

        @Test
        @DisplayName("msg с отсутствующим ключом возвращает сам ключ (graceful)")
        void msgMissingKeyReturnsKey() {
            String result = i18n.msg(BotLanguage.RU, "bot.nonexistent.key");
            assertThat(result).isEqualTo("bot.nonexistent.key");
        }

        @Test
        @DisplayName("msg с аргументами подставляет через MessageFormat")
        void msgWithArgs() {
            String result = i18n.msg(BotLanguage.RU, "bot.cancel.ok", "task_123");
            assertThat(result).contains("task_123").contains("отменён");
        }
    }

    @Nested
    @DisplayName("startExport: ошибочные пути")
    class StartExportErrorPaths {

        @Test
        @DisplayName("Без выбранного чата бот открывает меню и не запускает экспорт")
        void nullChatIdOffersMenu() {
            // CB_EXPORT_ALL без предварительного ввода username → session.getChatId() == null
            bot.consume(createCallbackUpdate(50L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock).sendWithKeyboard(eq(50L), eq(i18n.msg(BotLanguage.RU, "bot.start.help")), any(InlineKeyboardMarkup.class));
            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        }

        @Test
        @DisplayName("Активный экспорт существует (getActiveExport != null): сообщение о дублировании")
        void activeExportExistsSendsError() {
            when(jobProducerMock.getActiveExport(51L)).thenReturn("existing_task_id");

            // text → handleChatIdentifier → checkActiveExportAndNotify → send #1
            bot.consume(createTextMessageUpdate(51L, "@some_chat"));
            // callback CB_EXPORT_ALL → startExport → checkActiveExportAndNotify → send #2
            bot.consume(createCallbackUpdate(51L, ExportBot.CB_EXPORT_ALL));

            // Оба пути блокированы → enqueue ни разу не вызван
            verify(messengerMock).sendWithKeyboard(eq(51L), eq(i18n.msg(BotLanguage.RU, "bot.start.help")),
                    any(InlineKeyboardMarkup.class));
            verify(jobProducerMock, never()).enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString());
        }

        @Test
        @DisplayName("enqueue бросает IllegalStateException: сообщение о дублировании")
        void enqueueIllegalStateNotifiesUser() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString()))
                    .thenThrow(new IllegalStateException("duplicate"));

            bot.consume(createTextMessageUpdate(52L, "@chan"));
            bot.consume(createCallbackUpdate(52L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock).send(eq(52L), anyString());
        }

        @Test
        void maintenanceStartingBetweenButtonAndEnqueueShowsRemainingTime() {
            when(jobProducerMock.maintenanceSeconds()).thenReturn(0L, 0L, 30L);
            when(jobProducerMock.enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString()))
                    .thenThrow(new ExportJobProducer.WorkerUnavailableException());
            bot.consume(createTextMessageUpdate(53L, "@chan"));
            bot.consume(createCallbackUpdate(53L, ExportBot.CB_EXPORT_ALL));
            verify(messengerMock).send(eq(53L), contains("00:00:30"));
        }

        @Test
        void enqueueWithInvalidWorkerSessionNotifiesUserOfTemporaryOutage() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString()))
                    .thenThrow(new ExportJobProducer.WorkerUnavailableException());

            bot.consume(createTextMessageUpdate(53L, "@chan"));
            bot.consume(createCallbackUpdate(53L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock).editMessage(eq(53L), anyInt(),
                    contains(i18n.msg(BotLanguage.RU, "bot.error.export_unavailable")), any());
        }

        @Test
        @DisplayName("enqueue бросает RuntimeException: сообщение об ошибке очереди")
        void enqueueRuntimeExceptionNotifiesUser() {
            when(jobProducerMock.enqueue(anyLong(), anyLong(), anyString(), any(), any(), any(), anyString()))
                    .thenThrow(new RuntimeException("redis down"));

            bot.consume(createTextMessageUpdate(53L, "@chan"));
            bot.consume(createCallbackUpdate(53L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock).editMessage(eq(53L), anyInt(),
                    contains(i18n.msg(BotLanguage.RU, "bot.error.queue_fail")), any());
        }
    }

    @Nested
    @DisplayName("Метаданные бота")
    class BotMetadata {

        @Test
        @DisplayName("getBotToken возвращает токен")
        void botTokenIsReturned() {
            assertThat(bot.getBotToken()).isEqualTo("token");
        }

        @Test
        @DisplayName("getUpdatesConsumer возвращает сам объект")
        void updatesConsumerReturnsSelf() {
            assertThat(bot.getUpdatesConsumer()).isSameAs(bot);
        }
    }

    @Nested
    @DisplayName("processUpdate: граничные случаи")
    class ProcessUpdateEdgeCases {

        @Test
        @DisplayName("Update без message и без callback тихо игнорируется")
        void updateWithNoMessageNoCallbackIgnored() {
            Update update = new Update();
            update.setUpdateId(99);
            bot.consume(update);

            verify(messengerMock, never()).send(anyLong(), anyString());
            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), anyString(), any());
        }

        @Test
        @DisplayName("Сообщение не из приватного чата тихо игнорируется")
        void groupChatMessageIgnored() {
            Update update = new Update();
            update.setUpdateId(100);
            Message message = new Message();
            message.setMessageId(5);
            message.setText("/start");
            org.telegram.telegrambots.meta.api.objects.chat.Chat groupChat =
                    org.telegram.telegrambots.meta.api.objects.chat.Chat.builder()
                            .id(111L).type("supergroup").build();
            message.setChat(groupChat);
            User user = User.builder().id(123L).firstName("Test").isBot(false).build();
            message.setFrom(user);
            update.setMessage(message);

            bot.consume(update);

            verify(messengerMock, never()).send(anyLong(), anyString());
            verify(messengerMock, never()).sendWithKeyboard(anyLong(), anyString(), any());
        }

        @Test
        @DisplayName("Сообщение без текста в приватном чате тихо игнорируется")
        void privateMessageWithoutTextIgnored() {
            Update update = new Update();
            update.setUpdateId(101);
            Message message = new Message();
            message.setMessageId(6);
            org.telegram.telegrambots.meta.api.objects.chat.Chat chat =
                    org.telegram.telegrambots.meta.api.objects.chat.Chat.builder()
                            .id(123L).type("private").build();
            message.setChat(chat);
            User user = User.builder().id(123L).firstName("Test").isBot(false).build();
            message.setFrom(user);
            update.setMessage(message);

            bot.consume(update);

            verify(messengerMock, never()).send(anyLong(), anyString());
        }

        @Test
        @DisplayName("Исключение в processUpdate увеличивает счётчик ошибок, не бросает наружу")
        void exceptionInProcessUpdateDoesNotPropagate() {
            doThrow(new RuntimeException("unexpected"))
                    .when(messengerMock).sendWithKeyboard(anyLong(), anyString(), any());

            assertThatCode(() -> bot.consume(createTextMessageUpdate(123L, "/start")))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("publishBotUserSeen")
    class PublishBotUserSeen {

        @Test
        @DisplayName("С publisher: publish вызывается при получении callback")
        void publishCalledWithPublisher() {
            StatsStreamPublisher publisherMock = mock(StatsStreamPublisher.class);
            @SuppressWarnings("unchecked")
            ObjectProvider<StatsStreamPublisher> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(publisherMock);

            ExportBot botWithPublisher = buildBotWithPublisher(provider);
            botWithPublisher.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(publisherMock).publish(any());
        }

        @Test
        @DisplayName("Publisher бросает исключение: не пробрасывается наружу")
        void publishExceptionSwallowed() {
            StatsStreamPublisher publisherMock = mock(StatsStreamPublisher.class);
            doThrow(new RuntimeException("stats down")).when(publisherMock).publish(any());

            @SuppressWarnings("unchecked")
            ObjectProvider<StatsStreamPublisher> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(publisherMock);

            ExportBot botWithPublisher = buildBotWithPublisher(provider);
            assertThatCode(() -> botWithPublisher.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL)))
                    .doesNotThrowAnyException();
        }

        private ExportBot buildBotWithPublisher(ObjectProvider<StatsStreamPublisher> provider) {
            BotKeyboards keyboards = new BotKeyboards(i18n);
            BotSessionRegistry registry = new BotSessionRegistry();
            QueueDisplayBuilder qdBuilder = new QueueDisplayBuilder(i18n);
            ExportBotCommandHandler cmd = new ExportBotCommandHandler(
                    jobProducerMock, messengerMock, i18n, keyboards, registry, userUpserterMock, qdBuilder);
            ExportBotCallbackHandler cb = new ExportBotCallbackHandler(
                    jobProducerMock, messengerMock, i18n, keyboards, registry,
                    userUpserterMock, subscriptionServiceMock, cmd, mock(com.tcleaner.dashboard.service.FeedbackService.class));
            return new ExportBot("token", "https://test.example.com/dashboard/mini-app",
                    messengerMock, i18n, provider,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                    securityGateMock, cmd, cb);
        }
    }

    @Nested
    @DisplayName("Security gate: blacklist и flood protection")
    class SecurityGate {

        @Test
        @DisplayName("Заблокированный пользователь — сообщение тихо игнорируется")
        void blockedUserMessageIgnored() {
            when(securityGateMock.isBlocked(123L)).thenReturn(true);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock, never()).send(anyLong(), any());
            verify(messengerMock, never()).sendWithKeyboard(anyLong(), any(), any());
        }

        @Test
        @DisplayName("Заблокированный пользователь — callback тихо игнорируется")
        void blockedUserCallbackIgnored() {
            when(securityGateMock.isBlocked(123L)).thenReturn(true);

            bot.consume(createCallbackUpdate(123L, ExportBot.CB_EXPORT_ALL));

            verify(messengerMock, never()).editMessage(anyLong(), anyInt(), any(), any());
            verify(messengerMock).answerCallback("cb_" + ExportBot.CB_EXPORT_ALL);
        }

        @Test
        @DisplayName("Flood: превышение лимита — сообщение тихо игнорируется")
        void floodedUserMessageIgnored() {
            when(securityGateMock.isFlooded(123L)).thenReturn(true);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock, never()).send(anyLong(), any());
            verify(messengerMock, never()).sendWithKeyboard(anyLong(), any(), any());
        }

        @Test
        @DisplayName("Незаблокированный незафлуженный пользователь обрабатывается нормально")
        void normalUserProcessed() {
            when(securityGateMock.isBlocked(123L)).thenReturn(false);
            when(securityGateMock.isFlooded(123L)).thenReturn(false);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(messengerMock).sendWithKeyboard(eq(123L), any(), any());
        }

        @Test
        @DisplayName("isFlooded не вызывается если пользователь уже заблокирован")
        void floodNotCheckedForBlockedUser() {
            when(securityGateMock.isBlocked(123L)).thenReturn(true);

            bot.consume(createTextMessageUpdate(123L, "/start"));

            verify(securityGateMock, never()).isFlooded(anyLong());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0", "2147483648", "12345678901", "abc", "37extra"})
    void malformedTopicNeverOffersAnExportOfAnotherTarget(String suffix) {
        bot.consume(createTextMessageUpdate(123L, "https://t.me/public_channel/" + suffix));
        verify(messengerMock).sendWithKeyboard(eq(123L), eq(i18n.msg(BotLanguage.RU, "bot.error.invalid_format")), any());
        verify(messengerMock, never()).getChatInfo(anyString());
        verify(messengerMock, never()).sendWithKeyboard(anyLong(), contains("Чат:"), any());
    }

    @Test
    void feedbackAddressedToThisBotIsRecognizedCaseInsensitively() {
        var feedback = mock(FeedbackService.class);
        var handler = org.springframework.test.util.ReflectionTestUtils.getField(bot, "commandHandler");
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "feedback", feedback);
        when(feedback.submit(123L, "fixture")).thenReturn(FeedbackService.Result.SENT);
        bot.consume(createTextMessageUpdate(123L, "/feedback@FIXTURE_bot fixture"));
        verify(feedback).submit(123L, "fixture");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/start_typo", "/settings_typo",
            "/start@other_bot", "/settings@other_bot"})
    void unrelatedCommandDoesNotResetTheSelectedDateRange(String input) {
        beginDateRange();
        bot.consume(createTextMessageUpdate(123L, input));
        finishDateRange();
        verify(jobProducerMock).enqueue(eq(123L), eq(123L), eq("date_range_chat"), any(), any(), any(), anyString());
    }

    @Test
    void subscriptionCommandAddressedToAnotherBotCannotChangeState() {
        var commands = new BotSubscriptionCommands(subscriptionServiceMock,
                mock(com.tcleaner.dashboard.service.ingestion.ChatUpserter.class),
                mock(com.tcleaner.dashboard.repository.ChatRepository.class), userUpserterMock,
                new ChatEligibilityService(), messengerMock, i18n, new BotKeyboards(i18n));
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "subscriptionCommands", commands);
        var sub = com.tcleaner.dashboard.domain.ChatSubscription.builder().id(10L).botUserId(123L)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).build();
        when(subscriptionServiceMock.findOwned(123L, 10L)).thenReturn(Optional.of(sub));
        bot.consume(createTextMessageUpdate(123L, "/subscriptions@other_bot pause 10"));
        verify(subscriptionServiceMock, never()).pause(10L);
    }

    @Test
    void directTermsSupportReturnsToTermsAndClosesOriginalCard() {
        var passes = mock(RecapPasses.class);
        var stars = new BotStars(null, passes, i18n, userUpserterMock, messengerMock, null);
        when(messengerMock.sendAiStatusGetId(eq(52L), anyString(), any())).thenReturn(777);
        assertThat(stars.support(52L, "/terms")).isTrue();
        stars.visit(52L, 777, "billing:support");
        assertThat(stars.backAction(52L, 777, "fallback")).isEqualTo("billing:terms");
        stars.support(52L, "/terms", 777);
        assertThat(stars.backAction(52L, 777, "fallback")).isEqualTo("billing:back");
    }

    @Test
    void billingButtonsReuseTextPanelAndFallBackWhenMessageIdIsMissing() {
        var terms = createCallbackUpdate(52L, "billing:terms");
        ((Message) terms.getCallbackQuery().getMessage()).setText("Подписка");
        bot.consume(terms);
        verify(messengerMock).answerCallback(terms.getCallbackQuery().getId());

        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "stars", stars);
        bot.consume(terms);
        verify(stars).support(52L, "/terms", 777);
        var support = createCallbackUpdate(52L, "billing:support");
        var message = (Message) support.getCallbackQuery().getMessage();
        message.setText("Подписка");
        message.setMessageId(null);
        bot.consume(support);
        verify(messengerMock).sendWithKeyboard(eq(52L), eq(i18n.msg(BotLanguage.RU, "bot.feedback.reply")), any());
    }

    @Test
    void supportAliasesPreserveNavigationAndMissingPanelCopiesNavigation() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "stars", stars);
        when(stars.backAction(52L, 777, BotKeyboards.SETTINGS_BACK)).thenReturn("billing:terms");
        when(messengerMock.editMessage(eq(52L), eq(777), anyString(), any())).thenReturn(777);
        var help = createCallbackUpdate(52L, "billing:help");
        ((Message) help.getCallbackQuery().getMessage()).setText("Условия");
        bot.consume(help);
        verify(stars).visit(52L, 777, "billing:support");
        verify(messengerMock).editMessage(eq(52L), eq(777), eq(i18n.msg(BotLanguage.RU, "bot.feedback.reply")), any());
        var refund = createCallbackUpdate(52L, "billing:refund");
        ((Message) refund.getCallbackQuery().getMessage()).setMessageId(null);
        when(messengerMock.sendWithKeyboard(eq(52L), anyString(), any())).thenReturn(888);
        bot.consume(refund);
        verify(stars).copyNavigation(52L, 0, 888);
    }

    @Test
    void cancelDuringMaintenanceShowsTimeWithoutMutatingTheQueue() {
        when(jobProducerMock.maintenanceSeconds()).thenReturn(50L);
        bot.consume(createTextMessageUpdate(51L, "/cancel"));
        verify(messengerMock).send(eq(51L), contains("00:00:50"));
        verify(jobProducerMock, never()).currentExportReservation(anyLong());
    }

    @Test
    void maintenanceRecomputesCountdownForMessagesAndButtons() {
        when(jobProducerMock.maintenanceSeconds()).thenReturn(7201L, 3599L);
        bot.consume(createTextMessageUpdate(51L, "/start"));
        bot.consume(createCallbackUpdate(51L, 51L, "private", ExportBot.CB_EXPORT_ALL));
        verify(messengerMock).send(eq(51L), contains("02:00:01"));
        verify(messengerMock).send(eq(51L), contains("00:59:59"));
        verify(messengerMock).answerCallback(anyString());
        verify(jobProducerMock, never()).getActiveExport(anyLong());
    }

    @Test
    void privateScheduleConfirmationsSurviveMaintenanceFloodAndQueueSaturation() throws Exception {
        when(jobProducerMock.maintenanceSeconds()).thenReturn(300L);
        when(securityGateMock.isFlooded(51L)).thenReturn(true);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(subscriptionServiceMock.findById(1L)).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.empty();
        });
        var batch = new java.util.ArrayList<Update>();
        for (int i = 1; i <= 20; i++) {
            var click = createCallbackUpdate(51, "sub_confirm:" + i + ":g" + "a".repeat(24));
            click.setUpdateId(i);
            batch.add(click);
        }
        try {
            bot.consume(batch);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(bot.nextUpdatesRequest(20).getOffset()).isEqualTo(1);
        } finally {
            release.countDown();
        }
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> bot.nextUpdatesRequest(20).getOffset() == 21);
        for (long i = 1; i <= 20; i++) verify(subscriptionServiceMock).findById(i);
        bot.consume(createCallbackUpdate(51, "sub_confirm:21:single"));
        verify(subscriptionServiceMock).findById(21L);
        bot.consume(createCallbackUpdate(51, -100, "supergroup", "sub_confirm:22:token"));
        verify(subscriptionServiceMock, never()).findById(22L);
        verify(jobProducerMock, never()).maintenanceSeconds();
    }
}
