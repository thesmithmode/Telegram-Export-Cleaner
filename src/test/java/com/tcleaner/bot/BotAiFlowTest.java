package com.tcleaner.bot;

import com.tcleaner.ai.AiAnalysis;
import com.tcleaner.ai.AiExportController;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Document;
import org.telegram.telegrambots.meta.api.objects.User;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class BotAiFlowTest {
    private static final long OWNER = 42;
    private static final long OTHER = 51;
    private static final String FAKE = "sk-proj-synthetic_not_a_real_key1234";
    private static final String REPLACEMENT = "sk-proj-synthetic_invalid_key5678";
    private static final String EXPORT = "20261208 Synthetic day one\n20261209 Fixture line two\n";
    private static final AiProviders.Model MODEL = new AiProviders.Model("fixture", 28_000, null, null);

    @TempDir Path temp;
    private AiVault vault;
    private JdbcTemplate jdbc;
    private BotAiFlow flow;
    private BotMessenger messenger;
    private AiProviders.Adapter adapter;
    private AiExportController controller;

    @BeforeEach
    void init() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("ai.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        byte[] master = new byte[32];
        new java.security.SecureRandom().nextBytes(master);
        vault = new AiVault(jdbc, Base64.getEncoder().encodeToString(master), "");
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(anyLong())).thenReturn(Optional.of("en"));
        messenger = mock(BotMessenger.class);
        when(messenger.askSensitiveReply(anyLong(), anyString())).thenReturn(99);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var providers = mock(AiProviders.class);
        adapter = mock(AiProviders.Adapter.class);
        when(adapter.id()).thenReturn("openai");
        when(adapter.label()).thenReturn("Fixture GPT");
        when(adapter.models()).thenReturn(List.of(MODEL));
        when(providers.get("openai")).thenReturn(adapter);
        when(providers.adapters()).thenReturn(List.of(adapter));
        when(adapter.verify(any(byte[].class))).thenReturn(AiProviders.Verification.VERIFIED);
        flow = new BotAiFlow(vault, providers, messenger, i18n, users);
        controller = new AiExportController(vault, i18n, users);
    }

    @AfterEach
    void stop() {
        flow.shutdown();
    }

    @Test
    void syntheticExportFromSettingsToAnswerRequiresConsentAndIsolatesUsers(CapturedOutput output) {
        callback(OWNER, "ai:add");
        assertThat(flow.message(message(OWNER, "this is not a key"))).isTrue();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("That does not"), isNull());
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
        assertThat(flow.message(message(OWNER, "https://t.me/fixture"))).isFalse();
        verify(messenger, org.mockito.Mockito.times(2)).deleteSensitiveMessage(OWNER, 10);
        assertThat(vault.credentials(OTHER)).isEmpty();
        var key = vault.credentials(OWNER).getFirst();
        assertThatThrownBy(() -> vault.openKey(OTHER, key)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(jdbc.queryForObject("SELECT secret FROM ai_credentials", byte[].class)).isNotEqualTo(bytes(FAKE));

        String export = register(EXPORT);
        callback(OTHER, "ai:export:" + export);
        assertThatThrownBy(() -> vault.export(OTHER, export)).isInstanceOf(AiVault.Unavailable.class);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        String confirm = lastButton("ai:send:");
        callback(OTHER, confirm);
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());

        when(adapter.generate(any(), eq(MODEL), eq(AiAnalysis.SUMMARY), anyString())).thenAnswer(call -> {
            assertThat((byte[]) call.getArgument(0)).isEqualTo(bytes(FAKE));
            assertThat((String) call.getArgument(3)).contains("Synthetic day one").contains("[L2]");
            return "The fixture describes a day [L2]";
        });
        callback(OWNER, confirm);
        callback(OWNER, confirm);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("[L2] · 20261209"), isNull());
        verify(adapter).generate(any(), eq(MODEL), eq(AiAnalysis.SUMMARY), anyString());
        assertThat(output.getAll()).doesNotContain(FAKE, EXPORT);
    }

    @Test
    void invalidReplacementLeavesOldKeyAndDeleteRevokesIt(CapturedOutput output) {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        when(adapter.verify(any())).thenThrow(new AiProviders.Failure(AiProviders.Error.AUTH));
        callback(OWNER, "ai:replace:openai");
        flow.message(message(OWNER, REPLACEMENT));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider refused"), isNull());
        var old = vault.credentials(OWNER).getFirst();
        assertThat(vault.openKey(OWNER, old)).isEqualTo(bytes(FAKE));
        callback(OTHER, "ai:remove:openai:" + old.revision());
        assertThat(vault.openKey(OWNER, old)).isEqualTo(bytes(FAKE));
        callback(OWNER, "ai:remove:openai:" + old.revision());
        assertThatThrownBy(() -> vault.openKey(OWNER, old)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(output.getAll()).doesNotContain(FAKE, REPLACEMENT);
    }

    @Test
    void cancellationStopsInFlightMultipartAnalysisAndKeepsExportDownloadable() throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String data = EXPORT.repeat(1_200);
        String export = register(data);
        callback(OWNER, "ai:export:" + export);
        flow.message(message(OWNER, "What happened?"));
        String confirm = lastButton("ai:send:");
        assertThat(cancelFlow(flow, OWNER)).isTrue();
        callback(OWNER, confirm);
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
        callback(OWNER, "ai:export:" + export);
        flow.message(message(OWNER, "What happened?"));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(adapter.generate(any(), any(), eq("What happened?"), anyString())).thenAnswer(call -> {
            calls.incrementAndGet();
            started.countDown();
            assertThat(finish.await(2, TimeUnit.SECONDS)).isTrue();
            return "Never deliver this response [L1]";
        });
        callback(OWNER, lastButton("ai:send:"));
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(cancelFlow(flow, OWNER)).isTrue();
        finish.countDown();
        verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("Never deliver"), isNull());
        assertThat(calls.get()).isEqualTo(1);
        assertThat(vault.export(OWNER, export)).isEqualTo(bytes(data));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pollingCancellationStopsProviderCallsEvenWhenTheQueueIsFull(boolean globalLimit) throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT.repeat(1_200)));
        callback(OWNER, lastButton("ai:summary:"));
        var providerStarted = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        when(adapter.generate(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            providerStarted.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return "A response [L1]";
        });
        callback(OWNER, lastButton("ai:send:"));
        assertThat(providerStarted.await(5, TimeUnit.SECONDS)).isTrue();
        var blocked = new CountDownLatch(1);
        var releaseUpdates = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            blocked.countDown();
            assertThat(releaseUpdates.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).answerCallback("held");
        var bot = new ExportBot("synthetic", "https://example.test/mini-app", messenger,
                mock(BotI18n.class), mock(org.springframework.beans.factory.ObjectProvider.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), mock(BotSecurityGate.class),
                mock(ExportBotCommandHandler.class), mock(ExportBotCallbackHandler.class));
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", flow);
        var batch = new java.util.ArrayList<org.telegram.telegrambots.meta.api.objects.Update>();
        int limit = globalLimit ? 256 : 16;
        for (int i = 0; i < limit; i++) {
            long owner = globalLimit ? 1000L + i : OWNER;
            var query = new CallbackQuery();
            query.setId("held");
            query.setData("ai:large");
            Message source = message(owner, null);
            var chat = new org.telegram.telegrambots.meta.api.objects.chat.Chat(owner, "private");
            when(source.getChat()).thenReturn(chat);
            query.setFrom(source.getFrom());
            query.setMessage(source);
            var update = new org.telegram.telegrambots.meta.api.objects.Update();
            update.setCallbackQuery(query);
            batch.add(update);
        }
        try {
            bot.consume(batch);
            assertThat(blocked.await(5, TimeUnit.SECONDS)).isTrue();
            var cancel = new org.telegram.telegrambots.meta.api.objects.Update();
            Message command = message(OWNER, "/cancel");
            when(command.getChat()).thenReturn(new org.telegram.telegrambots.meta.api.objects.chat.Chat(OWNER, "private"));
            cancel.setMessage(command);
            bot.consume(List.of(cancel, cancel));
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Stopped remaining analysis"), isNull());
            releaseProvider.countDown();
            awaitAnalysisWorkers();
            verify(adapter).generate(any(), any(), anyString(), anyString());
        } finally {
            releaseProvider.countDown();
            releaseUpdates.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void decidedCancelsWaitingBehindOtherOwnersDoNotBlockRunningAnalysisCancellation() throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT.repeat(1_200)));
        callback(OWNER, lastButton("ai:summary:"));
        var analyzing = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var heldUpdates = new CountDownLatch(256);
        var releaseUpdates = new CountDownLatch(1);
        var selected = new CountDownLatch(256);
        when(adapter.generate(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            analyzing.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return "Answer [L1]";
        });
        org.mockito.Mockito.doAnswer(call -> {
            heldUpdates.countDown();
            assertThat(releaseUpdates.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).answerCallback("held");
        var handler = mock(ExportBotCommandHandler.class);
        when(handler.cancelCurrentExport(org.mockito.ArgumentMatchers.longThat(owner -> owner >= 1000)))
                .thenAnswer(call -> {
                    selected.countDown();
                    return null;
                });
        var bot = pollingBot(mock(BotSecurityGate.class), handler);
        var batch = new java.util.ArrayList<org.telegram.telegrambots.meta.api.objects.Update>();
        for (long owner = 1000; owner < 1256; owner++) {
            batch.add(pollingCallback(owner, "held", "ai:large"));
            batch.add(pollingMessage(owner, "/cancel"));
        }
        try {
            callback(OWNER, lastButton("ai:send:"));
            assertThat(analyzing.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(batch);
            assertThat(heldUpdates.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();

            bot.consume(List.of(pollingMessage(OWNER, "/cancel")));
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Stopped remaining analysis"), isNull());
            releaseProvider.countDown();
            awaitAnalysisWorkers();
            verify(adapter).generate(any(), any(), anyString(), anyString());
        } finally {
            releaseProvider.countDown();
            releaseUpdates.countDown();
            bot.shutdownUpdates();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pollingCancelsAnAcceptedConfirmationBeforeItCanRegisterAJob(boolean globalLimit) throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        String confirmation = lastButton("ai:send:");
        var held = new CountDownLatch(1);
        var releaseOwner = new CountDownLatch(1);
        var drained = new CountDownLatch(1);
        var releaseOthers = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            held.countDown();
            assertThat(releaseOwner.await(8, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).answerCallback("hold owner");
        org.mockito.Mockito.doAnswer(call -> {
            drained.countDown();
            return null;
        }).when(messenger).answerCallback("last");
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(releaseOthers.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).answerCallback("hold another owner");
        var bot = pollingBot(mock(BotSecurityGate.class), mock(ExportBotCommandHandler.class));
        var batch = new java.util.ArrayList<org.telegram.telegrambots.meta.api.objects.Update>();
        batch.add(pollingCallback(OWNER, "hold owner", "ai:large"));
        batch.add(pollingCallback(OWNER, "confirm", confirmation));
        int limit = globalLimit ? 256 : 16;
        for (int i = 2; i < limit; i++) {
            long owner = globalLimit && i < limit - 1 ? 1000L + i : OWNER;
            batch.add(pollingCallback(owner, i == limit - 1 ? "last" : owner == OWNER ? "filler" : "hold another owner", "ai:large"));
        }
        batch.add(pollingMessage(OWNER, "/cancel"));
        when(adapter.generate(any(), any(), anyString(), anyString())).thenReturn("Fresh answer [L1]");
        try {
            bot.consume(batch);
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            releaseOwner.countDown();
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            verify(adapter, org.mockito.Mockito.after(500).never()).generate(any(), any(), anyString(), anyString());

            releaseOthers.countDown();
            bot.consume(List.of(pollingCallback(OWNER, "new export", "ai:export:" + export),
                    pollingMessage(OWNER, "Focus on the new question")));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                    .until(() -> !lastButton("ai:send:").equals(confirmation));
            bot.consume(List.of(pollingCallback(OWNER, "new confirm", lastButton("ai:send:"))));
            verify(adapter, timeout(3000)).generate(any(), any(), eq("Focus on the new question"), anyString());
        } finally {
            releaseOwner.countDown();
            releaseOthers.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void aNewConfirmationCanRunWhileAnAlreadyStartedCancelledRequestFinishes() throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        String oldConfirm = lastButton("ai:send:");
        var oldStarted = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        when(adapter.generate(any(), any(), eq(AiAnalysis.SUMMARY), anyString())).thenAnswer(call -> {
            oldStarted.countDown();
            assertThat(releaseOld.await(8, TimeUnit.SECONDS)).isTrue();
            return "Old answer [L1]";
        });
        when(adapter.generate(any(), any(), eq("Fresh question"), anyString())).thenReturn("New answer [L1]");
        var bot = pollingBot(mock(BotSecurityGate.class), mock(ExportBotCommandHandler.class));
        try {
            bot.consume(List.of(pollingCallback(OWNER, "old confirmation", oldConfirm)));
            assertThat(oldStarted.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(pollingMessage(OWNER, "/cancel"),
                    pollingCallback(OWNER, "open again", "ai:export:" + export),
                    pollingMessage(OWNER, "Fresh question")));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                    .until(() -> !lastButton("ai:send:").equals(oldConfirm));
            bot.consume(List.of(pollingCallback(OWNER, "new confirmation", lastButton("ai:send:"))));
            verify(adapter, timeout(2000)).generate(any(), any(), eq("Fresh question"), anyString());
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("New answer"), isNull());
            releaseOld.countDown();
            awaitAnalysisWorkers();
            verify(messenger, never()).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Old answer"), isNull());
        } finally {
            releaseOld.countDown();
            bot.shutdownUpdates();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pollingFinalizesTheSelectedExportIndependentlyOfNotifications(boolean saturated) throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        var analyzing = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var notifying = new CountDownLatch(1);
        var releaseNotice = new CountDownLatch(1);
        var oldExportNotice = new CountDownLatch(1);
        var fillerStarted = new CountDownLatch(2);
        var fillersSubmitted = new CountDownLatch(18);
        when(adapter.generate(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            analyzing.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return "Answer [L1]";
        });
        org.mockito.Mockito.doAnswer(call -> {
            notifying.countDown();
            assertThat(releaseNotice.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Stopped remaining analysis"), isNull());
        org.mockito.Mockito.doAnswer(call -> {
            fillerStarted.countDown();
            assertThat(releaseNotice.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).send(org.mockito.ArgumentMatchers.longThat(owner -> owner >= 1000), isNull());
        org.mockito.Mockito.doAnswer(call -> {
            fillersSubmitted.countDown();
            return null;
        }).when(messenger).answerCallback("after filler");
        org.mockito.Mockito.doAnswer(call -> {
            oldExportNotice.countDown();
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(messenger).withTaskMessageLock(eq("old-export"), any());
        var producer = mock(ExportJobProducer.class);
        var active = new java.util.concurrent.atomic.AtomicReference<>("old-export");
        when(producer.currentExportReservation(OWNER)).thenAnswer(call -> active.get());
        var requested = new ExportJobProducer.CancelRequestResult(ExportJobProducer.CancelStatus.REQUESTED, false);
        when(producer.requestCancelIfCurrent(eq(OWNER), anyString())).thenReturn(requested);
        var sessions = new BotSessionRegistry();
        var handler = new ExportBotCommandHandler(producer, messenger, mock(BotI18n.class), mock(BotKeyboards.class),
                sessions, mock(BotUserUpserter.class), mock(QueueDisplayBuilder.class));
        var bot = pollingBot(mock(BotSecurityGate.class), handler);
        try {
            if (saturated) {
                for (long owner = 1000; owner < 1018; owner++) {
                    bot.consume(List.of(pollingMessage(owner, "/cancel"), pollingCallback(owner, "after filler", "ai:large")));
                }
                assertThat(fillerStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(fillersSubmitted.await(5, TimeUnit.SECONDS)).isTrue();
            }
            callback(OWNER, lastButton("ai:send:"));
            assertThat(analyzing.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(pollingMessage(OWNER, "/cancel")));
            verify(producer, timeout(2000)).completeCancelRequest(eq(OWNER), eq("old-export"), eq(requested), eq(false));
            if (!saturated) {
                assertThat(notifying.await(5, TimeUnit.SECONDS)).isTrue();
            }

            active.set("new-export");
            bot.consume(List.of(pollingMessage(OWNER, "@after_cancel")));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                    .until(() -> sessions.get(OWNER).getState() == UserSession.State.AWAITING_DATE_CHOICE);
            releaseNotice.countDown();
            releaseProvider.countDown();
            if (!saturated) {
                assertThat(oldExportNotice.await(5, TimeUnit.SECONDS)).isTrue();
            }
            verify(producer, never()).requestCancelIfCurrent(OWNER, "new-export");
            assertThat(sessions.get(OWNER).getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
        } finally {
            releaseNotice.countDown();
            releaseProvider.countDown();
            bot.shutdownUpdates();
        }
    }

    private ExportBot pollingBot(BotSecurityGate securityGate, ExportBotCommandHandler handler) {
        var bot = new ExportBot("synthetic", "https://example.test/mini-app", messenger,
                mock(BotI18n.class), mock(org.springframework.beans.factory.ObjectProvider.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), securityGate,
                handler, mock(ExportBotCallbackHandler.class));
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "aiFlow", flow);
        return bot;
    }

    private static org.telegram.telegrambots.meta.api.objects.Update pollingMessage(long owner, String text) {
        var update = new org.telegram.telegrambots.meta.api.objects.Update();
        Message source = message(owner, text);
        when(source.getChat()).thenReturn(new org.telegram.telegrambots.meta.api.objects.chat.Chat(owner, "private"));
        update.setMessage(source);
        return update;
    }

    private static org.telegram.telegrambots.meta.api.objects.Update pollingCallback(long owner, String id, String data) {
        var update = pollingMessage(owner, null);
        Message source = update.getMessage();
        update.setMessage(null);
        var query = new CallbackQuery();
        query.setId(id);
        query.setData(data);
        query.setFrom(source.getFrom());
        query.setMessage(source);
        update.setCallbackQuery(query);
        return update;
    }

    @Test
    void dataCannotBeSwappedBetweenOwnersAndVaultFailsClosedWithoutMaster() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        vault.save(OTHER, "openai", bytes(REPLACEMENT), true);
        jdbc.update("UPDATE ai_credentials SET secret=(SELECT secret FROM ai_credentials WHERE owner=?) WHERE owner=?",
                OWNER, OTHER);
        assertThatThrownBy(() -> vault.openKey(OTHER, vault.credentials(OTHER).getFirst()))
                .isInstanceOf(AiVault.Unavailable.class);
        var disabled = new AiVault(jdbc, "", "");
        assertThat(disabled.enabled()).isFalse();
        assertThatThrownBy(() -> disabled.openKey(OWNER, vault.credentials(OWNER).getFirst()))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class, names = {"QUOTA", "NETWORK"})
    void zaiCandidateRequiresExplicitProbeAndFailedReplacementPreservesActiveRevision(AiProviders.Error failure) {
        var zai = mock(AiProviders.Adapter.class);
        var providers = mock(AiProviders.class);
        when(providers.get("zai")).thenReturn(zai);
        when(providers.adapters()).thenReturn(List.of(zai, adapter));
        when(zai.id()).thenReturn("zai");
        when(zai.label()).thenReturn("Fixture GLM");
        when(zai.verify(any())).thenReturn(AiProviders.Verification.DEFERRED);
        when(zai.models()).thenReturn(List.of(MODEL));
        org.mockito.Mockito.doThrow(new AiProviders.Failure(failure)).doNothing().when(zai).probe(any(), eq(MODEL));
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(99, 101);
        vault.save(OWNER, "zai", bytes("fixture-active-key"), true);
        var active = vault.credentials(OWNER).getFirst();
        var local = new BotAiFlow(vault, providers, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class));
        try {
            var query = mock(CallbackQuery.class);
            var msg = message(OWNER, null);
            var user = msg.getFrom();
            when(query.getFrom()).thenReturn(user);
            when(query.getData()).thenReturn("ai:add");
            local.callback(query, msg);
            assertThat(local.isInteractive(OWNER)).isTrue();
            assertThat(local.canCancel(OWNER)).isTrue();
            assertThat(local.message(message(OWNER, "opaqueZai987654321.synthsuffix"))).isTrue();
            verify(zai, never()).verify(any());
            assertThat(vault.credentials(OWNER)).containsExactly(active);
            when(query.getData()).thenReturn(lastButton("ai:issuer:"));
            local.callback(query, msg);
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Verify the new key"), any());
            verify(zai, never()).probe(any(), any());
            assertThat(vault.credentials(OWNER)).containsExactly(active);
            when(query.getData()).thenReturn(lastButton("ai:probe:"));
            local.callback(query, msg);
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains(failure == AiProviders.Error.QUOTA ? "quota" : "Could not complete the provider request"), isNull());
            assertThat(vault.credentials(OWNER)).containsExactly(active);
            assertThat(vault.openKey(OWNER, active)).isEqualTo(bytes("fixture-active-key"));
            verify(messenger, timeout(2000).times(2)).askSensitiveReply(eq(OWNER), anyString());
            String replacement = "opaqueZai987654322.nextsynthetic";
            assertThat(local.message(message(OWNER, replacement))).isFalse();
            Message retry = message(OWNER, replacement);
            when(retry.getReplyToMessage().getMessageId()).thenReturn(101);
            assertThat(local.message(retry)).isTrue();
            verify(messenger, timeout(2000).times(2)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Verify the new key"), any());
            when(query.getData()).thenReturn(lastButton("ai:probe:"));
            local.callback(query, msg);
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
            assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst())).isEqualTo(bytes(replacement));
        } finally {
            local.shutdown();
        }
    }

    @Test
    void modelSelectionCustomPromptAndKeyRevisionAreBoundToConfirmation() {
        var alternate = new AiProviders.Model("fixture-alt", 28_000, null, null);
        when(adapter.models()).thenReturn(List.of(MODEL, alternate));
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:models:"));
        callback(OWNER, lastButton("ai:model:"));
        assertThat(flow.message(message(OWNER, null))).isTrue();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("Send a text instruction"),
                isNull());
        assertThat(flow.message(message(OWNER, "What happened?"))).isTrue();
        String consent = lastButton("ai:send:");
        vault.save(OWNER, "openai", bytes(REPLACEMENT), true);
        callback(OWNER, consent);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("AI analysis or this export"), isNull());
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void pastSnapshotsExpireAndArePurged() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String id = register(EXPORT);
        jdbc.update("UPDATE ai_exports SET expires_at = 0 WHERE id = ?", id);
        callback(OWNER, "ai:export:" + id);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("AI analysis"), isNull());
        vault.purgeExpired();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_exports", Long.class)).isZero();
        assertThatThrownBy(() -> vault.export(OWNER, id)).isInstanceOf(AiVault.Unavailable.class);
    }

    @Test
    void onlyOwnerCanRequestSnapshotOfDeliveredDocument() {
        var response = controller.offer(new AiExportController.OfferRequest(OWNER, 10, bytes(EXPORT).length));
        String action = response.getBody().get("callback");
        String id = action.substring("ai:offer:".length());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_exports", Integer.class)).isZero();
        callback(OTHER, action);
        verify(messenger, never()).readExportDocument(anyString(), org.mockito.ArgumentMatchers.anyInt());

        callback(OWNER, action);
        verify(messenger, never()).readExportDocument(anyString(), org.mockito.ArgumentMatchers.anyInt());
        var msg = message(OWNER, null);
        var document = mock(Document.class);
        when(msg.getDocument()).thenReturn(document);
        when(messenger.readExportDocument("fixture-document", bytes(EXPORT).length)).thenReturn(bytes(EXPORT));
        var query = mock(CallbackQuery.class);
        when(query.getData()).thenReturn(action);
        var from = msg.getFrom();
        when(query.getFrom()).thenReturn(from);
        assertThat(flow.callback(query, msg)).isTrue();
        verify(messenger, never()).readExportDocument(anyString(), org.mockito.ArgumentMatchers.anyInt());

        when(document.getFileId()).thenReturn("fixture-document");
        assertThat(flow.callback(query, msg)).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("API key"), any());
        assertThat(vault.export(OWNER, id)).isEqualTo(bytes(EXPORT));
        callback(OWNER, action);
        verify(messenger).readExportDocument("fixture-document", bytes(EXPORT).length);
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void repeatedOfferClicksShareTheDownloadWhileAnotherOfferCanProceed() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var otherStarted = new CountDownLatch(1);
        when(messenger.readExportDocument(eq("first"), anyInt())).thenAnswer(call -> {
            firstStarted.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return bytes(EXPORT);
        });
        when(messenger.readExportDocument(eq("other"), anyInt())).thenAnswer(call -> {
            otherStarted.countDown();
            return bytes(EXPORT);
        });
        try {
            var firstOffer = controller.offer(new AiExportController.OfferRequest(OWNER, 10, bytes(EXPORT).length));
            String action = firstOffer.getBody().get("callback");
            callbackForDocument(OWNER, action, "first");
            assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            callbackForDocument(OWNER, action, "first");
            openOfferedDocument(OTHER, "other");
            assertThat(otherStarted.await(3, TimeUnit.SECONDS)).isTrue();
            verify(messenger).readExportDocument(eq("first"), anyInt());
        } finally {
            release.countDown();
        }
        verify(messenger, timeout(5000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("API key"), any(InlineKeyboardMarkup.class));
        verify(messenger, timeout(5000)).sendSensitive(eq(OTHER),
                org.mockito.ArgumentMatchers.contains("API key"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void cancelInterruptsDownloadAndReopeningCannotStartAnotherUntilItExits() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var released = new java.util.concurrent.Semaphore(0);
        var otherStarted = new CountDownLatch(1);
        var originalContent = bytes(EXPORT);
        when(messenger.readExportDocument(eq("held"), anyInt())).thenAnswer(call -> {
            started.countDown();
            try {
                released.acquire();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                released.acquireUninterruptibly();
            }
            return originalContent;
        });
        when(messenger.readExportDocument(eq("other"), anyInt())).thenAnswer(call -> {
            otherStarted.countDown();
            return bytes(EXPORT);
        });
        String action = controller.offer(new AiExportController.OfferRequest(OWNER, 10, originalContent.length))
                .getBody().get("callback");
        try {
            callbackForDocument(OWNER, action, "held");
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cancelFlow(flow, OWNER)).isTrue();
            callbackForDocument(OWNER, action, "held");
            openOfferedDocument(OTHER, "other");
            assertThat(otherStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            verify(messenger).readExportDocument(eq("held"), anyInt());
            assertThat(flow.isInteractive(OWNER)).isFalse();
        } finally {
            released.release(2);
        }
        verify(messenger, timeout(5000)).sendSensitive(eq(OTHER),
                org.mockito.ArgumentMatchers.contains("API key"), any(InlineKeyboardMarkup.class));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> java.util.Arrays.equals(originalContent, new byte[originalContent.length]));
        assertThat(flow.isInteractive(OWNER)).isFalse();
        assertThatThrownBy(() -> vault.export(OWNER, action.substring("ai:offer:".length())))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "0123456789ab0123456789ab01234567.syntheticValue42",
            "sk-syntheticMoonshot1234567890"
    })
    void accidentallyPastedCredentialCannotBeConfirmedAsAnInstruction(String key) {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT));

        assertThat(flow.message(message(OWNER, key))).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        assertThatThrownBy(() -> lastButton("ai:send:")).isInstanceOf(java.util.NoSuchElementException.class);
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());

        assertThat(flow.message(message(OWNER, "release_notes_december_2026"))).isTrue();
        assertThat(lastButton("ai:send:")).startsWith("ai:send:");
    }

    private void openOfferedDocument(long owner, String fileId) {
        var offer = controller.offer(new AiExportController.OfferRequest(owner, 10, bytes(EXPORT).length));
        callbackForDocument(owner, offer.getBody().get("callback"), fileId);
    }

    private void callbackForDocument(long owner, String action, String fileId) {
        Message msg = message(owner, null);
        Document document = mock(Document.class);
        when(document.getFileId()).thenReturn(fileId);
        when(msg.getDocument()).thenReturn(document);
        CallbackQuery query = mock(CallbackQuery.class);
        when(query.getData()).thenReturn(action);
        User user = msg.getFrom();
        when(query.getFrom()).thenReturn(user);
        assertThat(flow.callback(query, msg)).isTrue();
    }

    @Test
    void anEarlierDownloadCannotReplaceANewerKeyPrompt() throws Exception {
        var response = controller.offer(new AiExportController.OfferRequest(OWNER, 10, bytes(EXPORT).length));
        String action = response.getBody().get("callback");
        var msg = message(OWNER, null);
        var document = mock(Document.class);
        when(document.getFileId()).thenReturn("delayed-document");
        when(msg.getDocument()).thenReturn(document);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(messenger.readExportDocument("delayed-document", bytes(EXPORT).length)).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return bytes(EXPORT);
        });
        var query = mock(CallbackQuery.class);
        var owner = msg.getFrom();
        when(query.getFrom()).thenReturn(owner);
        when(query.getData()).thenReturn(action);

        try {
            assertThat(flow.callback(query, msg)).isTrue();
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:add");
            release.countDown();
            verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains("to use AI analysis on this export"), any());
            assertThat(flow.message(message(OWNER, FAKE))).isTrue();
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
        } finally {
            release.countDown();
        }
    }

    @Test
    void disabledVaultAndInvalidOfferMetadataFailClosed() {
        var large = new AiExportController.OfferRequest(OWNER, 10, AiVault.MAX_BYTES + 1L);
        assertThat(controller.offer(large).getBody()).containsEntry("callback", "ai:large");
        var disabled = new AiVault(jdbc, "invalid base64", "");
        var otherController = new AiExportController(disabled, mock(BotI18n.class), mock(BotUserUpserter.class));
        assertThat(otherController.offer(large).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 10, 0))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.offer(new AiExportController.OfferRequest(-1, 10, 100))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 0, 100))
                .getStatusCode().value()).isEqualTo(400);
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenThrow(new IllegalStateException("synthetic DB failure"));
        var failing = new AiExportController(vault, mock(BotI18n.class), users);
        assertThat(failing.offer(new AiExportController.OfferRequest(OWNER, 10, 100))
                .getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void exportSetupReturnsToSameExportAndEnablesCustomQuestion() {
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:setup:"));
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("Send an instruction"), any(InlineKeyboardMarkup.class));
        assertThat(flow.message(message(OWNER, "Extract the key decisions."))).isTrue();
        when(adapter.generate(any(), eq(MODEL), eq("Extract the key decisions."), anyString()))
                .thenReturn("Decision [L1]");
        callback(OWNER, lastButton("ai:send:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("[L1] · 20261208"), isNull());
    }

    @Test
    void cancellationDuringKeyVerificationDiscardsTheCandidate() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(adapter.verify(any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return AiProviders.Verification.VERIFIED;
        });
        callback(OWNER, "ai:add");
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(cancelFlow(flow, OWNER)).isTrue();
        release.countDown();
        verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void selectingProviderUsesOnlyItsCredentialAndShowsSafeProviderError() {
        var other = mock(AiProviders.Adapter.class);
        when(other.id()).thenReturn("minimax");
        when(other.label()).thenReturn("Fixture MiniMax");
        when(other.models()).thenReturn(List.of(MODEL));
        var providers = mock(AiProviders.class);
        when(providers.get("minimax")).thenReturn(other);
        when(providers.get("openai")).thenReturn(adapter);
        when(providers.adapters()).thenReturn(List.of(adapter, other));
        vault.save(OWNER, "minimax", bytes(REPLACEMENT), false);
        vault.save(OWNER, "openai", bytes(FAKE), true);
        flow.shutdown();
        flow = new BotAiFlow(vault, providers, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class));
        callback(OWNER, "ai:keys");
        callback(OWNER, "ai:export:" + register(EXPORT));
        String choice = lastButton("ai:pick:");
        // Explicitly select MiniMax instead of assuming the first or most recently added key.
        callback(OWNER, choice.substring(0, choice.lastIndexOf(':')) + ":minimax");
        callback(OWNER, lastButton("ai:summary:"));
        when(other.generate(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            assertThat((byte[]) call.getArgument(0)).isEqualTo(bytes(REPLACEMENT));
            throw new AiProviders.Failure(AiProviders.Error.QUOTA);
        });
        callback(OWNER, lastButton("ai:send:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider reported a limit"), isNull());
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void rejectsForgedButtonsAndKeysOutsideSettingsWithoutChangingState() {
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        verify(adapter, never()).verify(any());
        callback(OWNER, "ai:export:not-an-export-id");
        callback(OWNER, "ai:large");
        assertThat(vault.credentials(OWNER)).isEmpty();
        assertThat(cancelFlow(flow, OWNER)).isFalse();
        var query = mock(CallbackQuery.class);
        assertThat(flow.callback(query, message(OWNER, null))).isFalse();
        when(query.getData()).thenReturn("ai:add");
        var user = message(OTHER, null).getFrom();
        when(query.getFrom()).thenReturn(user);
        assertThat(flow.callback(query, message(OWNER, null))).isTrue();
        assertThat(flow.isInteractive(OWNER)).isFalse();
    }

    @Test
    void customSetupDoesNotSendAnOpenAiShapedKeyToOpenAi() {
        var connection = mock(AiProviders.Adapter.class);
        when(connection.id()).thenReturn("c-fixture");
        when(connection.label()).thenReturn("Fixture Custom");
        when(connection.models()).thenReturn(List.of(MODEL));
        when(connection.verify(any())).thenReturn(AiProviders.Verification.DEFERRED);
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter, connection));
        when(registry.get("c-fixture")).thenReturn(connection);
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class));
        vault.save(OWNER, "c-fixture", bytes(REPLACEMENT), true);
        var active = vault.credentials(OWNER).getFirst();
        org.mockito.Mockito.doThrow(new AiProviders.Failure(AiProviders.Error.AUTH))
                .doNothing().when(connection).probe(any(), eq(MODEL));
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:custom:"));
        flow.message(message(OWNER, FAKE));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Verify the new key"), any());
        assertThat(vault.credentials(OWNER)).containsExactly(active);
        callback(OWNER, lastButton("ai:probe:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("refused this key"), isNull());
        assertThat(vault.credentials(OWNER)).containsExactly(active);
        assertThat(vault.openKey(OWNER, active)).isEqualTo(bytes(REPLACEMENT));
        flow.message(message(OWNER, FAKE));
        verify(messenger, timeout(2000).times(2)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Verify the new key"), any());
        callback(OWNER, lastButton("ai:probe:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("API key saved."), isNull());
        assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst())).isEqualTo(bytes(FAKE));
        verify(adapter, never()).verify(any());
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:models:"));
        callback(OWNER, lastButton("ai:custommodel:"));
        flow.message(message(OWNER, "https://not-a-model.test"));
        flow.message(message(OWNER, REPLACEMENT));
        flow.message(message(OWNER, "fixture_model_release_december_2026"));
        flow.message(message(OWNER, "Give me a brief account"));
        when(connection.generate(any(), any(), eq("Give me a brief account"), anyString()))
                .thenAnswer(call -> {
                    assertThat(((AiProviders.Model) call.getArgument(1)).id()).isEqualTo("fixture_model_release_december_2026");
                    return FAKE;
                });
        callback(OWNER, lastButton("ai:send:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider returned an unsupported"), isNull());
        verify(messenger, never()).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains(FAKE), any());
    }

    @Test
    void expiredSetupNeverSavesATokenAndSchedulerClearsExpiredState() {
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("openai")).thenReturn(adapter);
        var time = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), time::get);
        callback(OWNER, "ai:add");
        time.updateAndGet(t -> t.plusSeconds(601));
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(adapter, never()).verify(any());
        assertThat(flow.isInteractive(OWNER)).isFalse();

        callback(OWNER, "ai:add");
        time.updateAndGet(t -> t.plusSeconds(601));
        Message link = message(OWNER, "https://t.me/fixture");
        when(link.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(link)).isFalse();
        callback(OWNER, "ai:add");
        callback(OTHER, "ai:add");
        flow.expire();
        assertThat(flow.isInteractive(OTHER)).isTrue();
        time.updateAndGet(t -> t.plusSeconds(601));
        flow.expire();
        assertThat(flow.isInteractive(OWNER)).isFalse();
        assertThat(flow.isInteractive(OTHER)).isFalse();
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void staleOrMalformedInputsCannotTriggerSubmissionAfterReplacingAFlow() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        String oldSummary = lastButton("ai:summary:");
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, oldSummary);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        assertThat(flow.message(message(OWNER, " "))).isTrue();
        assertThat(flow.message(message(OWNER, "x".repeat(2001)))).isTrue();
        assertThat(flow.message(message(OWNER, "/unknown"))).isFalse();
        assertThat(flow.message(message(OWNER, "/settings"))).isFalse();
        callback(OWNER, "ai:replace:openai");
        assertThat(flow.message(message(OWNER, "sk-ant-synthetic_not_a_real_key1234"))).isTrue();
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:models:"));
        String model = lastButton("ai:model:");
        String id = model.split(":")[2];
        callback(OWNER, oldSummary);
        callback(OWNER, "ai:summary:" + id);
        callback(OWNER, "ai:custommodel:" + id);
        verify(adapter, never()).verify(any());
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());

        assertThat(flow.message(message(0, FAKE))).isFalse();
        Message foreign = message(OWNER, FAKE);
        when(foreign.getChatId()).thenReturn(OTHER);
        assertThat(flow.message(foreign)).isFalse();
        assertThat(flow.message(mock(Message.class))).isFalse();
    }

    @Test
    void usesKnownPriceSplitsLongAnswersAndStillRejectsDuplicateActiveJobs() throws Exception {
        var priced = new AiProviders.Model("fixture", 28_000, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE);
        when(adapter.models()).thenReturn(List.of(priced));
        var inflight = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String longAnswer = "x".repeat(3499) + "🌿 complete [L1]";
        when(adapter.generate(any(), eq(priced), anyString(), anyString())).thenAnswer(call -> {
            inflight.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return longAnswer;
        });
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String export = register(EXPORT);
        try {
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, lastButton("ai:summary:"));
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("USD"),
                    any(InlineKeyboardMarkup.class));
            callback(OWNER, lastButton("ai:send:"));
            assertThat(inflight.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(flow.canCancel(OWNER)).isTrue();
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, lastButton("ai:summary:"));
            callback(OWNER, lastButton("ai:send:"));
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    isNull());
        } finally {
            release.countDown();
        }
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("🌿 complete"), isNull());
        verify(adapter).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void cancellingDuringTheFirstAnswerMessageStopsTheRemainingMessages() throws Exception {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        var firstPart = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        when(adapter.generate(any(), any(), anyString(), anyString()))
                .thenReturn("a".repeat(3500) + "second piece [L1]");
        org.mockito.Mockito.doAnswer(call -> {
            firstPart.countDown();
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
            delivered.countDown();
            return null;
        }).when(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("aaaa"), isNull());
        var bot = pollingBot(mock(BotSecurityGate.class), mock(ExportBotCommandHandler.class));
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            callback(OWNER, lastButton("ai:send:"));
            assertThat(firstPart.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(pollingMessage(OWNER, "/cancel")));
            verify(messenger, timeout(3000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Stopped remaining analysis"), isNull());
        } finally {
            cancelled.countDown();
            bot.shutdownUpdates();
        }
        assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("second piece"), isNull());
    }

    @Test
    void rejectedAnalysisCanBeRetriedWithTheSameConfirmationExactlyOnce() throws Exception {
        var firstTwoStarted = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var queueMadeSpace = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var retriedCalls = new AtomicInteger();
        when(adapter.generate(any(), any(), anyString(), anyString())).thenAnswer(invocation -> {
            int count = calls.incrementAndGet();
            if (count <= 2) {
                firstTwoStarted.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } else {
                queueMadeSpace.countDown();
            }
            String chunk = invocation.getArgument(3);
            if (chunk.contains("Retry fixture")) {
                retriedCalls.incrementAndGet();
            }
            return "Fixture answer [L1]";
        });

        try {
            for (long user = 100; user < 110; user++) {
                vault.save(user, "openai", bytes(FAKE), true);
                String export = vault.register(user, bytes(EXPORT));
                callback(user, "ai:export:" + export);
                callback(user, lastButton("ai:summary:"));
                callback(user, lastButton("ai:send:"));
            }
            assertThat(firstTwoStarted.await(2, TimeUnit.SECONDS)).isTrue();
            vault.save(OWNER, "openai", bytes(FAKE), true);
            callback(OWNER, "ai:export:" + register("20261208 Retry fixture"));
            callback(OWNER, lastButton("ai:summary:"));
            String confirmation = lastButton("ai:send:");
            callback(OWNER, confirmation);
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    isNull());

            assertThat(cancelFlow(flow, 109)).isTrue();
            callback(OWNER, confirmation);
            verify(messenger).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Analysis queued"), isNull());
            release.countDown();
            assertThat(queueMadeSpace.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, confirmation);
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Fixture answer"), isNull());
            assertThat(retriedCalls.get()).isEqualTo(1);
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"),
                    isNull());
        } finally {
            release.countDown();
        }
    }

    @Test
    void blockedAnalysesDoNotDelayKeyChecksOrSendMoreCallsAfterDeadline() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        var registry = mock(AiProviders.class);
        when(registry.get("openai")).thenReturn(adapter);
        when(registry.adapters()).thenReturn(List.of(adapter));
        var model = new AiProviders.Model("small-fixture", 28_000, null, null);
        when(adapter.models()).thenReturn(List.of(model));
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), clock::get);

        var blocked = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(adapter.generate(any(), eq(model), anyString(), anyString())).thenAnswer(call -> {
            blocked.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return "Fixture answer [L1]";
        });
        try {
            for (long owner : new long[]{OWNER, OTHER, 81L}) {
                vault.save(owner, "openai", bytes(FAKE), true);
                String export = vault.register(owner, bytes(EXPORT.repeat(800)));
                callback(owner, "ai:export:" + export);
                callback(owner, lastButton("ai:summary:"));
                callback(owner, lastButton("ai:send:"));
            }
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            callback(82L, "ai:add");
            flow.message(message(82L, FAKE));
            verify(messenger, timeout(2000)).sendSensitive(eq(82L),
                    org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());

            clock.updateAndGet(time -> time.plusSeconds(121));
            release.countDown();
            verify(messenger, timeout(2000).times(3)).sendSensitive(anyLong(),
                    org.mockito.ArgumentMatchers.contains("two-minute analysis limit"), isNull());
            verify(adapter, org.mockito.Mockito.times(2)).generate(any(), eq(model), anyString(), anyString());
        } finally {
            release.countDown();
        }
    }

    @Test
    void limitsQueuedWorkAndCancelsCandidatesWithoutLeakingOrSendingThem() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(adapter.verify(any())).thenAnswer(call -> {
            started.countDown();
            release.await(3, TimeUnit.SECONDS);
            return AiProviders.Verification.VERIFIED;
        });
        try {
            for (long user = 100; user < 110; user++) {
                callback(user, "ai:add");
                assertThat(flow.message(message(user, FAKE))).isTrue();
            }
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OTHER, "ai:add");
            flow.message(message(OTHER, FAKE));
            verify(messenger).sendSensitive(eq(OTHER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    isNull());
            for (long user = 100; user < 110; user++) {
                assertThat(cancelFlow(flow, user)).isTrue();
            }
        } finally {
            release.countDown();
        }
        verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(anyLong(),
                org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
        verify(adapter, org.mockito.Mockito.times(2)).verify(any());
        assertThat(vault.credentials(OTHER)).isEmpty();
    }

    @Test
    void rejectsExpiredConsentAndAllowsDeletingAKeyForADisabledConnection() {
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("openai")).thenReturn(adapter);
        var time = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), time::get);
        vault.save(OWNER, "c-previous", bytes(REPLACEMENT), false);
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:keys");
        var old = vault.credentials(OWNER).stream().filter(c -> c.provider().equals("c-previous"))
                .findFirst().orElseThrow();
        callback(OWNER, "ai:remove:c-previous:" + old.revision());
        assertThat(vault.credentials(OWNER)).extracting(AiVault.Credential::provider).containsExactly("openai");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        time.updateAndGet(t -> t.plusSeconds(601));
        callback(OWNER, lastButton("ai:send:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"),
                isNull());
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void replyingWithAnInstructionContainingALinkContinuesTheAnalysis() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        assertThat(flow.message(message(OWNER, "Compare this with https://t.me/fixture please"))).isTrue();
        assertThat(lastButton("ai:send:")).isNotBlank();
    }

    @Test
    void slowTelegramReplyDoesNotPreventAnotherOwnerFromCancelling() throws Exception {
        callback(OTHER, "ai:add");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return 99;
        });
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> callback(OWNER, "ai:add"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.submit(() -> cancelFlow(flow, OTHER)).get(3, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void featureDisabledFailsClosedOnAiActionsButDoesNotConsumeExportLinks() {
        var disabled = new AiVault(jdbc, "", "");
        flow.shutdown();
        flow = new BotAiFlow(disabled, mock(AiProviders.class), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class));
        callback(OWNER, "ai:add");
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("AI analysis is not enabled"),
                isNull());
        assertThat(flow.message(message(OWNER, "https://t.me/fixture"))).isFalse();
        assertThat(flow.message(message(OWNER, "release_notes_december_2026"))).isFalse();
        verify(messenger, never()).deleteSensitiveMessage(anyLong(), org.mockito.ArgumentMatchers.anyInt());
        assertThat(cancelFlow(flow, OWNER)).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "true,true,true", "true,false,false", "false,true,false", "false,false,false"
    })
    void flagAndMasterKeyGateSettingsOldCallbacksAndOfferRegistration(
            boolean flag, boolean validKey, boolean expected) {
        String key = validKey ? Base64.getEncoder().encodeToString(new byte[32]) : "";
        var configured = new AiVault(jdbc, key, "", Boolean.toString(flag));
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var users = mock(BotUserUpserter.class);
        var keys = new BotKeyboards(i18n, configured);
        var keyboard = keys.settingsKeyboard(com.tcleaner.core.BotLanguage.EN, false);
        assertThat(keyboard.getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData()).filter(BotAiFlow::isAiCallback).count())
                .isEqualTo(expected ? 2 : 0);
        var endpoint = new AiExportController(configured, i18n, users);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("en"));
        assertThat(endpoint.offer(new AiExportController.OfferRequest(OWNER, 10, 42))
                .getStatusCode().value()).isEqualTo(expected ? 200 : 404);

        flow.shutdown();
        flow = new BotAiFlow(configured, mock(AiProviders.class), messenger, i18n, users);
        callback(OWNER, "ai:add");
        assertThat(flow.isInteractive(OWNER)).isEqualTo(expected);
        Message link = message(OWNER, "https://t.me/fixture");
        when(link.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(link)).isFalse();
        assertThat(keys.subConfirmKeyboard(com.tcleaner.core.BotLanguage.EN, 77L)
                .getKeyboard().getFirst().getFirst().getCallbackData()).isEqualTo("sub_confirm:77");
    }

    @Test
    void bothOfferSizesUseTheBotLanguageForTheirButton() {
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("de"));
        var endpoint = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users);
        var standard = endpoint.offer(new AiExportController.OfferRequest(OWNER, 10, 2_048)).getBody();
        var large = endpoint.offer(new AiExportController.OfferRequest(OWNER, 11, AiVault.MAX_BYTES + 1L)).getBody();

        assertThat(standard).containsEntry("label", "KI-Analyse starten");
        assertThat(standard.get("callback")).startsWith("ai:offer:");
        assertThat(large).containsEntry("label", "KI-Analyse starten").containsEntry("callback", "ai:large");
    }

    private void awaitAnalysisWorkers() throws InterruptedException {
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var idle = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        Runnable barrier = () -> {
            idle.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            requests.execute(barrier);
            requests.execute(barrier);
            assertThat(idle.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    private static boolean cancelFlow(BotAiFlow flow, long owner) {
        var analysis = flow.stopAnalysis(owner);
        flow.invalidateCurrentFlow(owner);
        boolean cleared = flow.clearCancelledFlow(owner);
        flow.notifyCancellation(owner, analysis, cleared);
        return analysis != null || cleared;
    }

    private String register(String content) {
        return vault.register(OWNER, bytes(content));
    }

    private void callback(long owner, String data) {
        var msg = message(owner, null);
        var query = mock(CallbackQuery.class);
        when(query.getData()).thenReturn(data);
        User from = msg.getFrom();
        when(query.getFrom()).thenReturn(from);
        assertThat(flow.callback(query, msg)).isTrue();
    }

    private static Message message(long account, String text) {
        var message = mock(Message.class);
        var user = mock(User.class);
        when(user.getId()).thenReturn(account);
        when(message.getFrom()).thenReturn(user);
        when(message.getChatId()).thenReturn(account);
        when(message.getMessageId()).thenReturn(10);
        var prompt = mock(Message.class);
        when(prompt.getMessageId()).thenReturn(99);
        when(message.getReplyToMessage()).thenReturn(prompt);
        when(message.hasText()).thenReturn(text != null);
        when(message.getText()).thenReturn(text);
        return message;
    }

    private String lastButton(String prefix) {
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("sendSensitive"))
                .map(call -> (InlineKeyboardMarkup) call.getArgument(2))
                .filter(java.util.Objects::nonNull)
                .flatMap(markup -> markup.getKeyboard().stream().flatMap(List::stream))
                .map(button -> button.getCallbackData()).filter(data -> data.startsWith(prefix))
                .reduce((a, b) -> b).orElseThrow();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void oldOrUnavailableReplyPromptDoesNotAcceptAKeyOrAnInstruction() {
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(0, 99);
        callback(OWNER, "ai:add");
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(adapter, never()).verify(any());
        callback(OWNER, "ai:add");
        var wrongReply = message(OWNER, FAKE);
        when(wrongReply.getReplyToMessage().getMessageId()).thenReturn(98);
        assertThat(flow.message(wrongReply)).isTrue();
        verify(adapter, never()).verify(any());
        assertThat(flow.message(message(OWNER, "ordinary unrelated content"))).isTrue();
        verify(adapter, never()).verify(any());

        vault.save(OWNER, "openai", bytes(FAKE), true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        var unrelatedInstruction = message(OWNER, "ordinary message");
        when(unrelatedInstruction.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(unrelatedInstruction)).isFalse();
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }

    @Test
    void cancellationDuringAnExplicitProviderProbePreservesTheExistingKey() throws Exception {
        var registry = mock(AiProviders.class);
        var zai = mock(AiProviders.Adapter.class);
        var priced = new AiProviders.Model("fixture-free", 28_000, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO);
        when(zai.id()).thenReturn("zai");
        when(zai.label()).thenReturn("Fixture GLM");
        when(zai.models()).thenReturn(List.of(priced));
        when(zai.verify(any())).thenReturn(AiProviders.Verification.DEFERRED);
        when(registry.get("zai")).thenReturn(zai);
        vault.save(OWNER, "zai", bytes("fixture-active"), true);
        var revision = vault.credentials(OWNER).getFirst();
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            started.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(zai).probe(any(), eq(priced));

        try {
            callback(OWNER, "ai:replace:zai");
            flow.message(message(OWNER, "opaqueZai987654321.synthsuffix"));
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains("input USD 0, output USD 0"), any());
            callback(OWNER, lastButton("ai:probe:"));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(cancelFlow(flow, OWNER)).isTrue();
            release.countDown();
            verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("API key saved"), isNull());
            assertThat(vault.credentials(OWNER)).containsExactly(revision);
        } finally {
            release.countDown();
        }
    }
    @Test
    void incompleteOrOverQuotaDocumentCannotCreateAnAnalysisConsent() {
        var response = controller.offer(new AiExportController.OfferRequest(OWNER, 10, bytes(EXPORT).length));
        String action = response.getBody().get("callback");
        var message = message(OWNER, null);
        var document = mock(Document.class);
        when(document.getFileId()).thenReturn("fixture-document");
        when(message.getDocument()).thenReturn(document);
        when(messenger.readExportDocument("fixture-document", bytes(EXPORT).length))
                .thenReturn(bytes("truncated"), bytes(EXPORT));
        var query = mock(CallbackQuery.class);
        var owner = message.getFrom();
        when(query.getFrom()).thenReturn(owner);
        when(query.getData()).thenReturn(action);
        assertThat(flow.callback(query, message)).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("AI analysis or this export"), isNull());

        jdbc.update("INSERT INTO ai_exports(id,owner,expires_at,byte_count,content) VALUES (?,?,?,?,?)",
                "existing snapshots", OWNER, java.time.Instant.now().plusSeconds(120).getEpochSecond(),
                16L * 1024 * 1024, new byte[1]);
        assertThat(flow.callback(query, message)).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The analysis storage limit"), isNull());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_exports", Integer.class)).isEqualTo(1);
        verify(adapter, never()).generate(any(), any(), anyString(), anyString());
    }
}
