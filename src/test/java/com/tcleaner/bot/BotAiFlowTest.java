package com.tcleaner.bot;

import com.tcleaner.ai.AiAnalysis;
import com.tcleaner.ai.AiExportController;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiValidationAdmission;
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
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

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
    private static final String RECAP_PROMPT = "💬 What would you like to know about the conversation?";
    private static final String EXPORT = "20261208 Synthetic day one\n20261209 Fixture line two\n";
    private static final AiProviders.Model MODEL = new AiProviders.Model("fixture", 28_000, null, null);

    @TempDir Path temp;
    private AiVault vault;
    private String masterKey;
    private JdbcTemplate jdbc;
    private BotAiFlow flow;
    private BotMessenger messenger;
    private AiProviders.Adapter adapter;
    private AiValidationAdmission validationAdmission;
    private AiExportController controller;

    @BeforeEach
    void init() {
        var ds = new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("ai.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
        byte[] master = new byte[32];
        new java.security.SecureRandom().nextBytes(master);
        masterKey = Base64.getEncoder().encodeToString(master);
        vault = new AiVault(jdbc, masterKey, "");
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(anyLong())).thenReturn(Optional.of("en"));
        messenger = mock(BotMessenger.class);
        when(messenger.sendSensitive(anyLong(), anyString(), any())).thenReturn(true);
        when(messenger.tryEditMessageWithOutcome(anyLong(), anyInt(), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.UPDATED);
        when(messenger.sendWithKeyboard(anyLong(), anyString(), any())).thenAnswer(call -> {
            messenger.sendSensitive(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return 0;
        });
        when(messenger.sendAiStatusGetId(anyLong(), anyString(), any())).thenAnswer(call -> {
            messenger.sendSensitive(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return 0;
        });
        var answerId = new AtomicInteger(900);
        when(messenger.sendSensitiveGetId(anyLong(), anyString(), any())).thenAnswer(call ->
                messenger.sendSensitive(call.getArgument(0), call.getArgument(1), call.getArgument(2))
                        ? answerId.incrementAndGet() : 0);
        when(messenger.deleteSensitiveMessage(anyLong(), anyInt())).thenReturn(true);
        when(messenger.removeInlineKeyboard(anyLong(), anyInt())).thenReturn(true);
        when(messenger.askSensitiveReply(anyLong(), anyString())).thenReturn(99);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var providers = mock(AiProviders.class);
        adapter = mock(AiProviders.Adapter.class);
        when(adapter.id()).thenReturn("openai");
        when(adapter.label()).thenReturn("Fixture GPT");
        when(adapter.models()).thenReturn(List.of(MODEL));
        when(providers.get("openai")).thenReturn(adapter);
        when(providers.adapters()).thenReturn(List.of(adapter));
        when(adapter.listTextModels(any(byte[].class))).thenReturn(List.of(MODEL));
        when(adapter.listTextCatalog(any(byte[].class))).thenAnswer(call -> new AiProviders.CatalogResult(
                adapter.listTextModels(call.getArgument(0)), AiProviders.CatalogState.AVAILABLE));
        when(providers.recapModel(any())).thenAnswer(call -> fixtureModel(call.getArgument(0)));
        validationAdmission = mock(AiValidationAdmission.class);
        when(validationAdmission.acquire(anyLong(), anyString())).thenReturn(new AiValidationAdmission.Decision(
                AiValidationAdmission.Status.ADMITTED, () -> { }));
        when(validationAdmission.acquireProbe(anyLong(), anyString())).thenReturn(new AiValidationAdmission.Decision(
                AiValidationAdmission.Status.ADMITTED, () -> { }));
        flow = new BotAiFlow(vault, providers, messenger, i18n, users, validationAdmission);
        controller = new AiExportController(vault, i18n, users);
    }

    @AfterEach
    void stop() {
        flow.shutdown();
    }

    @Test
    void effortSelectionPrecedesProbeAndIsBoundToTheSelectedModel() {
        var sol = new AiProviders.Model("gpt-6.2-sol", 28000, null, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(sol));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));
        String old = lastButton("ai:effort:");
        callback(OWNER, lastButton("ai:effortback:"));
        callback(OWNER, lastButton("ai:model:"));
        String current = lastButton("ai:effort:");
        assertThat(current).isNotEqualTo(old);
        String prefix = current.substring(0, current.lastIndexOf(':') + 1);
        callback(OWNER, prefix + "none");
        verify(adapter, never()).probeRecap(any(), any());
        callback(OWNER, prefix + "medium");
        callback(OWNER, lastButton("ai:probe:"));
        verifySaved(OWNER);
        verify(adapter).probeRecap(any(), eq(sol.withEffort("medium")));
        assertThat(vault.activeProfile(OWNER).orElseThrow().displayName()).isEqualTo("gpt-6.2-sol · medium");
    }

    @Test
    void shutdownWaitsForInterruptedWorkerCleanup() throws Exception {
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var cleanup = new java.util.concurrent.CompletableFuture<Void>();
        requests.execute(() -> {
            started.countDown();
            try {
                cleanup.get();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                cleanup.join();
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException ex) {
                throw new AssertionError(ex);
            }
        });
        try {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            var closing = java.util.concurrent.CompletableFuture.runAsync(flow::shutdown);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> closing.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            cleanup.complete(null);
            closing.get(2, TimeUnit.SECONDS);
            assertThat(requests.isTerminated()).isTrue();
        } finally {
            cleanup.complete(null);
        }
    }

    @Test
    void passCheckoutRequiresCurrentOfferForSameAccountAndNeverBillsOnView() {
        var passes = mock(RecapPasses.class);
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "passes", passes);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        callback(OWNER, "ai:pass");
        when(passes.enabled()).thenReturn(true);
        when(passes.salesOpen()).thenReturn(true);
        when(passes.routes()).thenReturn("free → openai");
        callback(OWNER, "ai:pass", 517);
        String buy = lastEditedButton(517, "ai:buy:");
        callback(OTHER, buy);
        verify(stars, never()).invoice(anyLong());
        callback(OWNER, buy);
        verify(stars).invoice(OWNER);
        var activePass = Optional.of(new RecapPasses.Pass("paid", 2000000000, 9, 1024));
        when(passes.active(OWNER)).thenReturn(activePass);
        when(passes.activeLegacy(OWNER)).thenReturn(activePass);
        callback(OWNER, buy);
        verify(stars).invoice(OWNER);
        callback(OWNER, "ai:pass");
        assertThat(cardActions(lastMarkup())).containsExactly(ExportBot.CB_SETTINGS_OPEN);
    }

    @Test
    void managedAccessDisclosesRouteAndRechecksRemainingBeforeEveryRequest() throws Exception {
        var passes = mock(RecapPasses.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "passes", passes);
        when(passes.enabled()).thenReturn(true);
        when(passes.routes()).thenReturn("free → openai");
        when(passes.disclosure("daily")).thenReturn("free");
        String open = "ai:export:" + register(EXPORT);
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily",0,3,1024)));
        when(passes.generateFree(eq(OWNER), anyString(), eq(EXPORT), any())).thenReturn("Daily answer");
        callback(OWNER, open);
        var summary = lastButton("ai:summary:");
        callback(OWNER, summary);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Daily answer"), any(InlineKeyboardMarkup.class));
        callback(OWNER, summary);
        verify(passes).generateFree(eq(OWNER), anyString(), eq(EXPORT), any());
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily",0,0,1024)));
        callback(OWNER, open);
        assertThat(lastButton("ai:pass")).isEqualTo("ai:pass");
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid",2000000000,1,1)));
        callback(OWNER, open);
        assertThat(lastButton("ai:pickrecap:")).isNotBlank();
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid",2000000000,1,1024)));
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn("Paid answer");
        callback(OWNER, open);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Paid answer"), any(InlineKeyboardMarkup.class));
        verify(adapter, never()).generateRecap(any(), any(), any(), any());
        callback(OWNER, lastButton("ai:another:"));
        var stale = lastButton("ai:summary:");
        when(passes.access(OWNER)).thenReturn(Optional.empty());
        callback(OWNER, stale);
        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
    }

    private InlineKeyboardMarkup editPassCard(String action, InlineKeyboardMarkup markup) {
        var card = message(OWNER, "Recap");
        when(card.getReplyMarkup()).thenReturn(markup);
        callback(card, action);
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("tryEditMessageWithOutcome"))
                .filter(call -> call.getArgument(1, Integer.class) == 10)
                .map(call -> (InlineKeyboardMarkup) call.getArgument(3))
                .reduce((a, b) -> b).orElseThrow();
    }

    private List<String> cardActions(InlineKeyboardMarkup card) {
        return card.getKeyboard().stream().flatMap(List::stream)
                .map(InlineKeyboardButton::getCallbackData).toList();
    }

    @Test
    void deliveryRecoverySurvivesPassOfferAndStaleInvoiceAfterPaymentWithoutNewCharge() throws Exception {
        var passes = paidAccess();
        String export = "ai:export:" + register(EXPORT);
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn("Saved answer");
        when(messenger.sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class))).thenReturn(false, true);
        callback(OWNER, export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String delivery = lastButton("ai:redeliver:");
        assertThat(flow.isInteractive(OWNER)).isFalse();
        var offer = editPassCard("ai:pass", lastMarkup());
        assertThat(cardActions(offer)).contains(delivery, export)
                .noneMatch(a -> a.startsWith("ai:retry:") || a.startsWith("ai:otherkey:"));
        String buy = cardActions(offer).stream().filter(a -> a.startsWith("ai:buy:")).findFirst().orElseThrow();
        var activePass = Optional.of(new RecapPasses.Pass("new", 2000000000, 5, 1024));
        when(passes.active(OWNER)).thenReturn(activePass);
        when(passes.activeLegacy(OWNER)).thenReturn(activePass);
        var active = editPassCard(buy, offer);
        assertThat(cardActions(active)).containsExactlyInAnyOrder(delivery, export, ExportBot.CB_SETTINGS_OPEN);
        callback(OWNER, delivery, 10);
        awaitAnalysisWorkers();
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class));
        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
    }

    @Test
    void expiredRecapScreenOffersRecoveryWithoutAuthorizingARequest() {
        var clock = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        var registry = mock(AiProviders.class);
        when(registry.get("openai")).thenReturn(adapter);
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), clock::get);
        var passes = paidAccess();
        String export = "ai:export:" + register(EXPORT);
        callback(OWNER, export, 10);
        String action = lastEditedButton(10, "ai:summary:");
        clock.updateAndGet(t -> t.plusSeconds(601));
        callback(OWNER, action, 10);
        assertThat(lastEditedButton(10, "ai:export:")).isEqualTo(export);
        callback(OWNER, export, 10);
        assertThat(lastEditedButton(10, "ai:summary:")).isNotEqualTo(action);
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void staleRecapAfterRestartLinksToMainMenuAndSettings() {
        var original = "ai:summary:" + java.util.UUID.randomUUID();
        var row = new InlineKeyboardRow(InlineKeyboardButton.builder().text("Recap").callbackData(original).build());
        var card = editPassCard(original, InlineKeyboardMarkup.builder().keyboard(List.of(row)).build());
        assertThat(cardActions(card)).doesNotContain(BotKeyboards.NEW_EXPORT).contains(ExportBot.CB_SETTINGS_OPEN,
                BotKeyboards.SETTINGS_BACK).doesNotContain(original);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void failedGenerationKeepsOriginalQuestionThroughThePassScreen() throws Exception {
        var passes = paidAccess();
        String export = "ai:export:" + register(EXPORT);
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any()))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.TIMEOUT));
        callback(OWNER, export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String retry = lastButton("ai:retry:");
        String otherKey = lastButton("ai:otherkey:");
        var offer = editPassCard("ai:pass", lastMarkup());
        assertThat(cardActions(offer)).contains(retry, otherKey, export);
        callback(OWNER, retry, 10);
        assertThat(lastEditedButton(10, "ai:resume:")).isNotBlank();
        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
    }

    @Test
    void pausedOfferRebuildsOnlyValidUniqueNavigationAndRetainsNoUntrustedLabels() {
        var passes = paidAccess();
        when(passes.salesOpen()).thenReturn(false);
        String export = "ai:export:" + register(EXPORT);
        var rows = List.of("ai:redeliver:bogus", export + ":extra", "ai:buy:stale", "ai:add",
                        "ai:summary:" + java.util.UUID.randomUUID(), export, export).stream()
                .map(action -> new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text("untrusted").callbackData(action).build())).toList();
        var paused = editPassCard("ai:buy:stale", InlineKeyboardMarkup.builder().keyboard(rows).build());
        assertThat(cardActions(paused)).containsExactlyInAnyOrder(export, "billing:terms", "billing:support",
                ExportBot.CB_SETTINGS_OPEN);
        assertThat(paused.getKeyboard().stream().flatMap(List::stream).map(InlineKeyboardButton::getText))
                .doesNotContain("untrusted");
    }

    @Test
    void dailyLimitAndPersonalSetupKeepExportReachableAfterSessionLoss() throws Exception {
        var passes = paidAccess();
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily", 0, 0, 1024)));
        String export = "ai:export:" + register(EXPORT);
        callback(OWNER, export);
        assertThat(currentActions()).contains(export, "ai:pass");
        callback(OWNER, lastButton("ai:pickrecap:"));
        assertThat(currentActions()).contains(export, "ai:pass", "ai:add");
        flow.clearCancelledFlow(OWNER);
        var offer = editPassCard("ai:pass", lastMarkup());
        assertThat(cardActions(offer)).contains(export);
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("new", 2000000000, 5, 1024)));
        callback(OWNER, export, 10);
        assertThat(lastEditedButton(10, "ai:summary:")).isNotBlank();
        awaitAnalysisWorkers();
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
    }

    private RecapPasses paidAccess() {
        var passes = mock(RecapPasses.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "passes", passes);
        when(passes.enabled()).thenReturn(true);
        when(passes.salesOpen()).thenReturn(true);
        when(passes.routes()).thenReturn("free → openai");
        when(passes.disclosure("daily")).thenReturn("free");
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 2, 1024)));
        return passes;
    }

    private RecapQuota serviceAccess() {
        var passes = paidAccess();
        when(passes.recurringEnabled()).thenReturn(true);
        when(passes.recurringSalesOpen()).thenReturn(true);
        var luna = mock(com.tcleaner.ai.OpenAiRecapService.class);
        when(luna.enabled()).thenReturn(true);
        when(luna.count(anyString(), anyString())).thenReturn(40000);
        when(luna.generateService(anyString(), anyString(), any())).thenAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Synthetic answer", 40000, 30000, 123);
        });
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-passes.sql"),
                new ClassPathResource("db/changelog/recap-admin.sql"),
                new ClassPathResource("db/changelog/recap-quota.sql"),
                new ClassPathResource("db/changelog/recap-recurring.sql"),
                new ClassPathResource("db/changelog/export-premium.sql"),
                new ClassPathResource("db/changelog/god-mode.sql")).execute(jdbc.getDataSource());
        var quota = new RecapQuota(jdbc, vault);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "luna", luna);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "quota", quota);
        return quota;
    }

    @Test
    void serviceQueueChargesOnceAndRequiresConsentAfterBonus() throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(quota.pending()).hasSize(1);
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
        assertThat(quota.bonus(OWNER, export)).isTrue();
        callback(OWNER, lastButton("ai:another:"));
        assertThat(flow.message(message(OWNER, "question one"))).isTrue();
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
        jdbc.update("UPDATE recap_bonus SET expires=unixepoch()-1");
        callback(OWNER, lastButton("ai:another:"));
        flow.message(message(OWNER, "expired question"));
        assertThat(quota.pending()).hasSize(1);
        callback(OWNER, lastButton("ai:dequeue:"));
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
    }

    @Test
    void serviceDeliveryResumesWithoutAnotherGenerationOrNewFreePeriod() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BotAiFlow.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var quota = serviceAccess();
            String export = register(EXPORT);
            when(messenger.sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("Synthetic answer"), any(InlineKeyboardMarkup.class)))
                    .thenReturn(false, true);
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, lastButton("ai:summary:"));
            flow.pumpRecaps();
            awaitAnalysisWorkers();
            assertThat(quota.pendingExport(OWNER)).contains(export);
            assertThat(quota.free(OWNER).expires()).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, lastButton("ai:redeliver:"));
            awaitAnalysisWorkers();
            assertThat(quota.pendingExport(OWNER)).isEmpty();
            assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
            assertThat(quota.free(OWNER).expires()).isPositive();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isOne();
            var luna = (com.tcleaner.ai.OpenAiRecapService)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
            verify(luna).generateService(anyString(), anyString(), any());
            var timings = events.list.stream().map(event -> event.getFormattedMessage())
                    .filter(message -> message.startsWith("Recap generation ")).toList();
            assertThat(timings).hasSize(1);
            assertThat(timings.getFirst()).matches("Recap generation outcome=success elapsedMs=[0-9]+");
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void serviceRestoresInterruptedHoldWithoutReplayingProviderOperation() {
        var quota = serviceAccess();
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        var entry = quota.pending().getFirst();
        quota.reserve(entry, 500);
        flow.pumpRecaps();
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(currentActions()).contains("ai:export:" + export);
    }

    @Test
    void paidQuoteRequiresOneConfirmationAndNeverTouchesFreeBalance() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(quota.pending()).isEmpty();
        var confirmation = lastButton("ai:charge:");
        callback(OWNER, confirmation);
        callback(OWNER, confirmation);
        assertThat(quota.pending()).hasSize(1);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders", Integer.class)).isEqualTo(99);
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(jdbc.queryForObject("SELECT cached FROM recap_usage", Integer.class)).isEqualTo(30000);
    }

    @Test
    void passCardShowsCombinedBalanceAndAccessEndWithoutRenewal() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("new",2000000000,360,1048575,
                List.of(new RecapPasses.Bucket(1999000000,40),new RecapPasses.Bucket(2000000000,320)))));
        callback(OWNER,"ai:pass");
        verify(messenger).sendSensitive(eq(OWNER),org.mockito.ArgumentMatchers.argThat(t -> t.startsWith("Balance: 10 tokens\n\nBalance: 360 tokens\nAccess until: ") && t.split("MSK", -1).length == 2),any());
    }

    @Test
    void serviceCanBeSelectedWithoutForgettingPrivateProfile() {
        serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:usebot:"));
        assertThat(vault.activeProfile(OWNER)).isEmpty();
        assertThat(vault.profiles(OWNER)).hasSize(1);
        var configured = new RecapPasses(jdbc, vault, mock(AiProviders.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), "",
                "fixture", true, 999L);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "passes", configured);
        callback(OWNER, "ai:pass");
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(InlineKeyboardButton::getUrl).filter(java.util.Objects::nonNull))
                .isEmpty();
        assertThat(currentActions()).doesNotContain("billing:terms", "billing:support");
        assertThat(currentActions()).containsExactly(ExportBot.CB_SETTINGS_OPEN);
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:default:"));
        assertThat(vault.activeProfile(OWNER)).isPresent();
    }

    @Test
    void godModeFollowupQuestionNeverRequestsPaymentOrUsesFreeTokens() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(?,'admin',1)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.god(OWNER)).thenReturn(true);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(quota.pending()).hasSize(1);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        assertThat(quota.pending()).hasSize(1);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE delta<0", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_free", Integer.class)).isZero();
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        verify(luna, org.mockito.Mockito.times(2)).generateService(anyString(), anyString(), any());
    }

    @Test
    void servicePaidFollowupQuestionUsesOneConfirmationAndSettlesCachedPrice() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class))
                .isEqualTo(99);

        callback(OWNER, lastButton("ai:another:"));
        assertThat(flow.message(message(OWNER, "Which decisions changed?"))).isTrue();
        awaitAnalysisWorkers();
        var confirmation = lastButton("ai:charge:");
        callback(OWNER, confirmation);
        assertThat(quota.pending()).hasSize(1);
        callback(OWNER, confirmation);
        flow.pumpRecaps();
        awaitAnalysisWorkers();

        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class))
                .isEqualTo(98);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE kind='question' AND delta=-1",
                Integer.class)).isOne();
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void followupRefundsUnusedReservationAfterCacheDiscount() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        when(luna.count(anyString(), anyString())).thenReturn(100000);
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(100000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Answer", 100000, 40000, 1);
        }).when(luna).generateService(anyString(), anyString(), any());
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:charge:"));
        assertThat(quota.pending().getFirst().ceiling()).isEqualTo(5);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(96);
        assertThat(jdbc.queryForObject("SELECT delta FROM recap_usage WHERE kind='question'", Integer.class)).isEqualTo(-3);
    }

    @Test
    void oneTokenFollowupStartsWithoutConfirmation() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        when(luna.count(anyString(), anyString())).thenReturn(20000);
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).hasSize(1);
        assertThat(quota.pending().getFirst().ceiling()).isEqualTo(1);
    }

    @Test
    void followupPriceIncreaseRequiresNewConsentBeforeReservation() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(100000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Answer", 100000, 0, 1);
        }).when(luna).generateService(anyString(), anyString(), any());
        when(luna.count(anyString(), anyString())).thenReturn(60000);
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("up to 3"), any());
        String firstConfirmation = lastButton("ai:charge:");
        callback(OWNER, firstConfirmation);
        assertThat(quota.pending().getFirst().ceiling()).isEqualTo(3);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(99);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("up to 5"), any());
        callback(OWNER, firstConfirmation);
        assertThat(quota.pending()).isEmpty();
        callback(OWNER, lastButton("ai:charge:"));
        assertThat(quota.pending()).hasSize(1);
        assertThat(quota.pending().getFirst().ceiling()).isEqualTo(5);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(94);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE kind='question' AND delta=-5", Integer.class)).isOne();
    }

    @Test
    void decliningIncreasedFollowupQuoteDoesNotCharge() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(100000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Answer", 100000, 0, 1);
        }).when(luna).generateService(anyString(), anyString(), any());
        when(luna.count(anyString(), anyString())).thenReturn(60000);
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("up to 3"), any());
        String firstConfirmation = lastButton("ai:charge:");
        callback(OWNER, firstConfirmation);
        assertThat(quota.pending().getFirst().ceiling()).isEqualTo(3);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(99);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("up to 5"), any());
        callback(OWNER, firstConfirmation);
        assertThat(quota.pending()).isEmpty();
        callback(OWNER, "ai:export:" + export);
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(99);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE kind='question'", Integer.class)).isZero();
    }

    @Test
    void decliningInitialFollowupQuoteDoesNotCharge() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(100000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Answer", 100000, 0, 1);
        }).when(luna).generateService(anyString(), anyString(), any());
        when(luna.count(anyString(), anyString())).thenReturn(60000);
        assertThat(flow.message(message(OWNER, "Question"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("up to 3"), any());
        callback(OWNER, "ai:export:" + export);
        assertThat(quota.pending()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(99);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE kind='question'", Integer.class)).isZero();
    }

    @Test
    void serviceProviderQuotaFailureRestoresReservationAndPreservesPrivateProfile() throws Exception {
        var quota = serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var profile = vault.activeProfile(OWNER).orElseThrow();
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            throw new AiProviders.Failure(AiProviders.Error.QUOTA);
        }).when(luna).generateService(anyString(), anyString(), any());
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();

        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        assertThat(vault.activeProfile(OWNER)).contains(profile);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("unavailable"), isNull());
    }

    @Test
    void serviceCancellationAfterReservationReturnsFreeAttemptWithoutLoggingUsage() throws Exception {
        var quota = serviceAccess();
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        var reserved = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var providerMayReturn = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            reserved.countDown();
            try {
                providerMayReturn.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            stopped.countDown();
            throw new java.util.concurrent.CancellationException();
        }).when(luna).generateService(anyString(), anyString(), any());
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        assertThat(reserved.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);

        assertThat(cancelFlow(flow, OWNER)).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(quota.queued(OWNER)).isFalse();
        providerMayReturn.countDown();
        assertThat(stopped.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Synthetic answer"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void serviceSelectionRejectsStaleRevisionAndStaleQueueCancellation() {
        var quota = serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var profile = vault.activeProfile(OWNER).orElseThrow();
        callback(OWNER, "ai:usebot:00000000-0000-0000-0000-000000000001");
        assertThat(vault.activeProfile(OWNER)).contains(profile);

        callback(OWNER, "ai:dequeue:00000000-0000-0000-0000-000000000002");
        assertThat(quota.queued(OWNER)).isFalse();
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("expired"), isNull());
    }

    @Test
    void serviceDisabledUsesConfiguredLegacyAccessWithoutCallingServiceProvider() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        when(luna.enabled()).thenReturn(false);
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn("Legacy answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();

        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
        verify(luna, never()).generateService(anyString(), anyString(), any());
        assertThat(quota.queued(OWNER)).isFalse();
        verify(messenger).sendSensitive(eq(OWNER), eq("Legacy answer"), any(InlineKeyboardMarkup.class));
    }

    private String managedRecovery(String tail) {
        return vault.rememberRecap(OWNER, register(EXPORT), new AiVault.Credential("managed", "paid", true),
                "Original question", true, new AiProviders.Model("managed", 1024, null, null), tail);
    }

    private List<String> currentActions() {
        return lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData()).toList();
    }

    @Test
    void disablingSalesOrChangingTheRouteInvalidatesAnOutstandingOffer() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        callback(OWNER, "ai:pass");
        var passes = paidAccess();
        callback(OWNER, "ai:pass");
        String buy = lastButton("ai:buy:");
        when(passes.routes()).thenReturn("updated");
        callback(OWNER, buy);
        String refreshed = lastButton("ai:buy:");
        assertThat(refreshed).isNotEqualTo(buy);
        when(passes.salesOpen()).thenReturn(false);
        callback(OWNER, refreshed);
        assertThat(currentActions()).noneMatch(a -> a.startsWith("ai:buy:"));
        verify(stars, never()).invoice(anyLong());
    }

    @Test
    void exhaustedSubscriptionRequiresExplicitChoiceBeforeUsingPersonalKey() throws Exception {
        var passes = paidAccess();
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 0, 1024)));
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Personal answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        assertThat(currentActions()).doesNotContain("ai:pass").noneMatch(a -> a.startsWith("ai:summary:"));
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Personal answer"), any(InlineKeyboardMarkup.class));
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void generationTimingIsLoggedOnceWithoutPrivateData(boolean succeeds) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BotAiFlow.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
            var generation = when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT)));
            if (succeeds) generation.thenReturn("Personal answer");
            else generation.thenThrow(new AiProviders.Failure(AiProviders.Error.NETWORK));
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            awaitAnalysisWorkers();
            var timings = events.list.stream().map(event -> event.getFormattedMessage())
                    .filter(message -> message.startsWith("Recap generation ")).toList();
            assertThat(timings).hasSize(1);
            assertThat(timings.getFirst()).matches("Recap generation outcome="
                    + (succeeds ? "success" : "failure") + " elapsedMs=[0-9]+");
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void freeAllowanceDoesNotOverrideAnExistingPersonalProfile() throws Exception {
        var passes = paidAccess();
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily", 0, 3, 1024)));
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Personal answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Personal answer"), any(InlineKeyboardMarkup.class));
        verify(passes, never()).generateFree(anyLong(), anyString(), anyString(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"paid", "daily", "renewed"})
    void changedOrExhaustedSubscriptionCannotSpendOnOldConsent(String id) throws Exception {
        var passes = paidAccess();
        callback(OWNER, "ai:export:" + register(EXPORT));
        String summary = lastButton("ai:summary:");
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass(id,
                id.equals("daily") ? 0 : 2000000000, id.equals("paid") ? 0 : 3, 1024)));
        callback(OWNER, summary);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("action expired"), isNull());
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
        verify(passes, never()).generateFree(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void quotaRaceAtReservationShowsPassOptionsWithoutRegeneration() throws Exception {
        var passes = paidAccess();
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any()))
                .thenThrow(new RecapPasses.Exhausted());
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("subscription has expired"), any());
        assertThat(currentActions()).contains("ai:pass").anyMatch(a -> a.startsWith("ai:otherkey:"))
                .noneMatch(a -> a.startsWith("ai:retry:") || a.startsWith("ai:recovermodel:"));
        callback(OWNER, lastButton("ai:otherkey:"));
        assertThat(currentActions()).contains("ai:pass", "ai:add");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class,
            names = {"AUTH", "OVERLOAD", "TIMEOUT", "NETWORK", "RESPONSE"})
    void managedFailuresRequireNewConsentAndKeepPersonalKeyVerified(AiProviders.Error error) throws Exception {
        var ownerAlerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "ownerAlerts", ownerAlerts);
        var passes = paidAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER);
        when(passes.generate(eq(OWNER), eq("paid"), eq("Original question"), eq(EXPORT), any()))
                .thenThrow(new AiProviders.Failure(error));
        callback(OWNER, "ai:retry:" + managedRecovery(null));
        callback(OWNER, lastButton("ai:resume:"));
        awaitAnalysisWorkers();
        if (error == AiProviders.Error.OVERLOAD || error == AiProviders.Error.TIMEOUT || error == AiProviders.Error.NETWORK || error == AiProviders.Error.RESPONSE)
            verify(ownerAlerts, timeout(3000)).failed(eq(OWNER), any(OwnerAlerts.Fault.class));
        assertThat(vault.activeProfile(OWNER)).isEqualTo(original);
        assertThat(currentActions()).contains("ai:pass").noneMatch(a -> a.startsWith("ai:recovermodel:"));
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily", 0, 1, 1024)));
        when(passes.generateFree(eq(OWNER), eq("Original question"), eq(EXPORT), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(3).run();
            return "Recovered on free";
        });
        callback(OWNER, lastButton("ai:retry:"));
        verify(passes, never()).generateFree(anyLong(), anyString(), anyString(), any());
        String resume = lastButton("ai:resume:");
        callback(OWNER, resume);
        awaitAnalysisWorkers();
        callback(OWNER, resume);
        awaitAnalysisWorkers();
        verify(passes).generateFree(eq(OWNER), eq("Original question"), eq(EXPORT), any());
        verify(messenger).sendSensitive(eq(OWNER), eq("Recovered on free"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void anotherQuestionAfterExpiryOffersSetupAndReturnsToCurrentAllowance() {
        var passes = paidAccess();
        String another = "ai:another:" + managedRecovery(null);
        when(passes.access(OWNER)).thenReturn(Optional.empty());
        callback(OWNER, another);
        assertThat(currentActions()).contains(another, "ai:pass", "ai:add");
        when(passes.enabled()).thenReturn(false);
        callback(OWNER, another);
        assertThat(currentActions()).contains(another, "ai:add").doesNotContain("ai:pass");
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily", 0, 1, 1024)));
        callback(OWNER, another);
        assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:summary:"))
                .noneMatch(a -> a.startsWith("ai:resume:") || a.startsWith("ai:custom:"));
        verify(passes, never()).generateFree(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void redeliveryAfterRefundKeepsEmojiIntactWithoutAnotherCharge() throws Exception {
        var passes = paidAccess();
        when(passes.access(OWNER)).thenReturn(Optional.empty());
        String prefix = "x".repeat(3499);
        String id = managedRecovery(prefix + "🚀tail");
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(OWNER, prefix, null);
        verify(messenger).sendSensitive(eq(OWNER), eq("🚀tail"), any(InlineKeyboardMarkup.class));
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        verify(passes, never()).access(OWNER);
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void redeliveryWithoutSavedAnswerCannotTriggerGeneration() throws Exception {
        var passes = paidAccess();
        String id = managedRecovery(null);
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("action expired"), isNull());
        assertThat(vault.recovery(OWNER, id)).isPresent();
        verify(passes, never()).generate(anyLong(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void scheduledCheckpointCannotBeRedeliveredByManualCallback() throws Exception {
        String id = managedRecovery("Scheduled answer");
        String export = vault.recovery(OWNER, id).orElseThrow().exportId();
        var results = mock(ScheduledResultStore.class);
        when(results.ownsPendingDelivery(OWNER, export, id)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", results);
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Scheduled answer"), any());
        assertThat(vault.unsentAnswer(OWNER, id)).contains("Scheduled answer");
    }

    @Test
    void manualContinuationOfFinishedScheduledExportCanBeRedelivered() throws Exception {
        String id = managedRecovery("Manual answer");
        String export = vault.recovery(OWNER, id).orElseThrow().exportId();
        var results = mock(ScheduledResultStore.class);
        when(results.contains(OWNER, export)).thenReturn(true);
        when(results.ownsPendingDelivery(OWNER, export, id)).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", results);
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Manual answer"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void duplicateRecoveryClicksStayBlockedUntilFinalDeliveryIsAcknowledged() throws Exception {
        var passes = paidAccess();
        String id = managedRecovery("Saved answer");
        var sending = new CountDownLatch(1);
        var release = new java.util.concurrent.CompletableFuture<Boolean>();
        when(messenger.sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class))).thenAnswer(call -> {
            sending.countDown();
            return release.join();
        });
        try {
            callback(OWNER, "ai:redeliver:" + id);
            assertThat(sending.await(3, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:retry:" + id);
            assertThat(flow.stopAnalysis(OWNER)).isNull();
            callback(OWNER, "ai:redeliver:" + id);
            verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains("queue is busy"), isNull());
        } finally {
            release.complete(true);
        }
        awaitAnalysisWorkers();
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        verify(messenger).sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class));
        verify(passes, never()).access(OWNER);
    }

    @Test
    void purgingExpiredSnapshotDuringSendDoesNotTruncateTheAnswerOrExtendRetention() throws Exception {
        String first = "x".repeat(3500);
        String id = managedRecovery(first + "Final part");
        String export = vault.recovery(OWNER, id).orElseThrow().exportId();
        when(messenger.sendSensitive(OWNER, first, null)).thenAnswer(call -> {
            jdbc.update("UPDATE ai_exports SET expires_at=0 WHERE id=?", export);
            jdbc.update("UPDATE ai_recap_recovery SET expires_at=0 WHERE id=?", id);
            vault.purgeExpired();
            return true;
        });
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Final part"), any(InlineKeyboardMarkup.class));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_recap_recovery WHERE export_id=?",
                Integer.class, export)).isZero();
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void supersededRecoveryStopsAtFirstAcknowledgementAndPreservesNewAnswer() throws Exception {
        String first = "x".repeat(3500);
        String id = managedRecovery(first + "Old tail");
        String export = vault.recovery(OWNER, id).orElseThrow().exportId();
        var replacement = new java.util.concurrent.atomic.AtomicReference<String>();
        when(messenger.sendSensitive(OWNER, first, null)).thenAnswer(call -> {
            replacement.set(vault.rememberRecap(OWNER, export, new AiVault.Credential("managed", "paid", true),
                    "Next question", true, MODEL, "New tail"));
            return true;
        });
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Old tail"), any(InlineKeyboardMarkup.class));
        assertThat(vault.unsentAnswer(OWNER, replacement.get())).contains("New tail");
    }

    @Test
    void deadlineInDeliveryQueueOffersSameSavedAnswerWithoutRegeneration() throws Exception {
        var ownerAlerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "ownerAlerts", ownerAlerts);
        String id = managedRecovery("Waiting for delivery");
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var deadlines = (java.util.concurrent.ScheduledThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
        var occupied = new CountDownLatch(2);
        var resume = new java.util.concurrent.CompletableFuture<Void>();
        try {
            for (int i = 0; i < 2; i++) {
                requests.execute(() -> {
                    occupied.countDown();
                    resume.join();
                });
            }
            assertThat(occupied.await(3, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:redeliver:" + id);
            java.util.Objects.requireNonNull(deadlines.getQueue().peek()).run();
            verify(messenger, timeout(3000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains("Telegram didn’t confirm delivery"), any());
            verify(ownerAlerts, timeout(3000)).failed(OWNER, OwnerAlerts.Fault.DELIVERY);
            assertThat(currentActions()).containsExactly("ai:redeliver:" + id);
            assertThat(vault.unsentAnswer(OWNER, id)).contains("Waiting for delivery");
        } finally {
            resume.complete(null);
        }
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Waiting for delivery"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void cancelledPaidAttemptCannotAdvanceToAnotherRoute() throws Exception {
        var passes = paidAccess();
        var started = new CountDownLatch(1);
        var resume = new java.util.concurrent.CompletableFuture<Void>();
        var nextRoute = new AtomicInteger();
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenAnswer(call -> {
            Runnable check = call.getArgument(4);
            check.run();
            started.countDown();
            resume.join();
            check.run();
            nextRoute.incrementAndGet();
            return "Unexpected answer";
        });
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(flow.stopAnalysis(OWNER)).isEqualTo(BotAiFlow.CancelNotice.STARTED);
            var deadlines = (java.util.concurrent.ScheduledThreadPoolExecutor)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
            java.util.Objects.requireNonNull(deadlines.getQueue().peek()).run();
        } finally {
            resume.complete(null);
        }
        awaitAnalysisWorkers();
        assertThat(nextRoute.get()).isZero();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Unexpected answer"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void failedStartCardEditUsesReplacementForPaidCompletion() throws Exception {
        var passes = paidAccess();
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn("Paid result");
        callback(OWNER, "ai:export:" + register(EXPORT), 731);
        String summary = lastEditedButton(731, "ai:summary:");
        when(messenger.tryEditMessageWithOutcome(eq(OWNER), eq(731), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        org.mockito.Mockito.doReturn(777).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessage(eq(OWNER), eq(777), anyString(), any())).thenReturn(true);
        callback(OWNER, summary, 731);
        awaitAnalysisWorkers();
        verify(messenger).tryEditSensitiveText(eq(OWNER), eq(777), eq("Paid result"), any());
        verify(messenger).deleteSensitiveMessage(OWNER, 777);
        verify(messenger).sendSensitive(eq(OWNER), eq("Paid result"), any(InlineKeyboardMarkup.class));
        verify(messenger, never()).tryEditMessage(eq(OWNER), eq(731), anyString(), any());
    }

    @Test
    void persistentStatusEditFailureFallsBackToOneAnswerWithControlsWithoutNewCharge() throws Exception {
        var passes = paidAccess();
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn("Paid result");
        callback(OWNER, "ai:export:" + register(EXPORT), 731);
        callback(OWNER, lastEditedButton(731, "ai:summary:"), 731);
        awaitAnalysisWorkers();
        verify(messenger).deleteSensitiveMessage(OWNER, 731);
        assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:another:"));
        verify(messenger).sendSensitive(eq(OWNER), eq("Paid result"), any(InlineKeyboardMarkup.class));
        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
    }

    @Test
    void failedKeyScreenEditBindsNavigationToReplacementCard() {
        when(messenger.tryEditMessageWithOutcome(eq(OWNER), eq(712), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        var markup = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        org.mockito.Mockito.doReturn(714).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        callback(OWNER, "ai:add", 712);
        verify(messenger).sendAiStatusGetId(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("Which service issued"),
                markup.capture());
        var issuer = markup.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        callback(OWNER, issuer, 712);
        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
        callback(OWNER, issuer, 714);
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void deniedCatalogExceptionDoesNotDiscardTheSavedKey() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.listTextCatalog(any())).thenThrow(new AiProviders.Failure(AiProviders.Error.CATALOG_FORBIDDEN));
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:configure:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("does not allow this account"), any());
        assertThat(vault.activeProfile(OWNER)).isPresent();
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void finalRecapEditReplacesStatusWithAnswer() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var ready = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        org.mockito.Mockito.doReturn(135).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditSensitiveText(eq(OWNER), eq(135), eq("Complete"), any())).thenAnswer(call -> {
            attempts.incrementAndGet();
            return true;
        });
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenAnswer(call -> {
            ready.await(3, TimeUnit.SECONDS);
            return "Complete";
        });
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        ready.countDown();
        awaitAnalysisWorkers();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(4))
                .untilAsserted(() -> assertThat(attempts.get()).isEqualTo(1));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void catalogSupportsSearchAndFreeFilterWithoutChangingTheProfile() {
        var free = new AiProviders.Model("Free-Choice", 10000, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        when(adapter.listTextModels(any())).thenReturn(List.of(MODEL, free));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        callback(OWNER, lastButton("ai:free:"));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getText())).contains("Free-Choice").doesNotContain("fixture");
        callback(OWNER, lastButton("ai:search:"));
        assertThat(flow.message(message(OWNER, "choice"))).isTrue();
        callback(OWNER, lastButton("ai:model:"));
        callback(OWNER, lastButton("ai:probe:"));
        verifySaved(OWNER);
        verify(adapter).probeRecap(any(), eq(free));
    }

    @Test
    void emptySearchCanBeClearedAndCurrentModelCanBeLocatedWithoutAProbe() {
        var models = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new AiProviders.Model("fixture-" + i, 28_000, null, null)).toList();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), models.getLast());
        when(adapter.listTextModels(any())).thenReturn(models);
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:configure:"));
        awaitModels();
        callback(OWNER, lastButton("ai:current:"));
        assertThat(lastButton("ai:model:")).endsWith(":9");
        callback(OWNER, lastButton("ai:search:"));
        callback(OWNER, lastButton("ai:backsearch:"));
        assertThat(lastButton("ai:model:")).endsWith(":9");
        callback(OWNER, lastButton("ai:search:"));
        assertThat(flow.message(message(OWNER, "no such fixture"))).isTrue();
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData())).noneMatch(data -> data.startsWith("ai:model:"));
        callback(OWNER, lastButton("ai:resetsearch:"));
        assertThat(lastButton("ai:model:")).endsWith(":7");
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void snapshotShowsLoadingAndReusesThatCardForTheModeChoice() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        org.mockito.Mockito.doReturn(717).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.readExportDocument(eq("snapshot"), anyInt())).thenReturn(bytes(EXPORT));
        openOfferedDocument(OWNER, "snapshot");
        awaitAnalysisWorkers();
        verify(messenger).sendAiStatusGetId(eq(OWNER), eq("Loading the export…"), any());
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(717),
                org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), keyboard.capture());
        assertThat(cardActions(keyboard.getValue())).anyMatch(action -> action.startsWith("ai:summary:"));
    }

    @Test
    void anotherQuestionStillPromptsAfterKeyReplacement() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var saved = vault.activeProfile(OWNER).orElseThrow();
        String id = vault.rememberRecap(OWNER, register(EXPORT), saved.credential(), "Old question", false, MODEL);
        vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
        callback(OWNER, "ai:another:" + id);
        callback(OWNER, lastButton("ai:pickprofile:"));
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void oneOffCatalogExplainsForbiddenListingAndKeepsProfileChoice() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.listTextCatalog(any())).thenReturn(
                new AiProviders.CatalogResult(List.of(), AiProviders.CatalogState.FORBIDDEN));
        openFailedRecapChoice();
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("does not allow this account"), any());
        assertThat(vault.activeProfile(OWNER)).isPresent();
    }

    @Test
    void directReplyOnlyTargetsTheCurrentChoiceCard() {
        serviceAccess();
        org.mockito.Mockito.doReturn(99).when(messenger).sendWithKeyboard(eq(OWNER), anyString(), any());
        callback(OWNER, "ai:export:" + register(EXPORT));
        var stale = message(OWNER, "old reply");
        when(stale.getReplyToMessage().getMessageId()).thenReturn(98);
        assertThat(flow.message(stale)).isFalse();
        var unrelated = message(OWNER, "ignore");
        when(unrelated.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(unrelated)).isFalse();
        assertThat(flow.message(message(OWNER, "Only decisions"))).isTrue();
        verify(messenger, never()).deleteSensitiveMessage(OWNER, 99);
        assertThat(lastEditedButton(99, "ai:charge:")).isNotBlank();
        assertThat(flow.message(message(OWNER, "duplicate"))).isFalse();
    }

    @Test
    void backFromKeySetupRestoresThePickerAndThenTheExactError() {
        serviceAccess();
        String other = "ai:otherkey:" + managedRecovery(null);
        var row = new InlineKeyboardRow(InlineKeyboardButton.builder().text("Other key").callbackData(other).build());
        var error = InlineKeyboardMarkup.builder().keyboardRow(row).build();
        var picker = editPassCard(other, error);
        assertThat(cardActions(picker)).hasSize(2).contains("ai:add");
        callback(OWNER, "ai:add", 10);
        callback(OWNER, latestBack(10), 10);
        assertThat(latestBack(10)).startsWith("ai:profileback:");
        callback(OWNER, latestBack(10), 10);
        verify(messenger).tryEditMessageWithOutcome(OWNER, 10, "Recap", error);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void privateFailureSkipsTheFailedKeyAndBackRetracesModelSelection() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Original question", false, MODEL);
        String other = "ai:otherkey:" + id;
        String models = "ai:recovermodel:" + id;
        var error = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("Other key").callbackData(other).build(),
                InlineKeyboardButton.builder().text("Models").callbackData(models).build())).build();
        var picker = editPassCard(other, error);
        assertThat(cardActions(picker)).hasSize(2).contains("ai:add");
        assertThat(editPassCard(latestBack(10), picker)).isEqualTo(error);
        editPassCard(models, error);
        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(10), eq("Choose a model"), any());
        callback(OWNER, lastEditedButton(10, "ai:oncemodel:"), 10);
        callback(OWNER, lastEditedButton(10, "ai:oncemodels:"), 10);
        verify(messenger, org.mockito.Mockito.times(2)).tryEditMessageWithOutcome(eq(OWNER), eq(10), eq("Choose a model"), any());
        callback(OWNER, lastEditedButton(10, "ai:recapback:"), 10);
        verify(messenger, org.mockito.Mockito.times(2)).tryEditMessageWithOutcome(OWNER, 10, "Recap", error);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void profileFromRecapRestoresTheOriginalCardAndLimitRechecksAccess() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var stars = new BotStars(null, passes, new BotI18n(new BotI18nConfig().botMessageSource()),
                mock(BotUserUpserter.class), messenger, null, mock(RecapSubscriptions.class));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        String export = "ai:export:" + register(EXPORT);
        var row = new InlineKeyboardRow(InlineKeyboardButton.builder().text("Export").callbackData(export).build());
        var result = InlineKeyboardMarkup.builder().keyboardRow(row).build();
        var profile = editPassCard("ai:pass", result);
        assertThat(cardActions(profile)).contains("ai:backrecap").doesNotContain(export);
        assertThat(editPassCard("ai:backrecap", profile)).isEqualTo(result);
        assertThat(stars.takeRecap(OWNER, 10)).isNull();
        when(passes.recurringSalesOpen()).thenReturn(false);
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var limit = editPassCard(export, result);
        assertThat(cardActions(limit)).contains("ai:pass");
        var balance = editPassCard("ai:pass", limit);
        jdbc.update("DELETE FROM recap_free WHERE owner=?", OWNER);
        assertThat(cardActions(editPassCard("ai:backrecap", balance))).anyMatch(a -> a.startsWith("ai:summary:"));
    }

    @Test
    void consumedRecapBackCannotReplayTheCard() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var stars = new BotStars(null, passes, new BotI18n(new BotI18nConfig().botMessageSource()),
                mock(BotUserUpserter.class), messenger, null, mock(RecapSubscriptions.class));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        var export = InlineKeyboardButton.builder().text("Export").callbackData("ai:export:" + register(EXPORT)).build();
        var result = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(export)).build();
        var profile = editPassCard("ai:pass", result);
        String back = latestBack(10);
        assertThat(editPassCard(back, profile)).isEqualTo(result);
        callback(OWNER, back, 10);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("expired"), isNull());
        verify(messenger).tryEditMessageWithOutcome(OWNER, 10, "Recap", result);
    }

    @Test
    void paidProfileShowsOnlyBalanceAndEndDateWhenSalesClose() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 1, 1024)));
        when(passes.recurringSalesOpen()).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", mock(BotStars.class));
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), eq("Balance: 10 tokens\n\nBalance: 1 token\nAccess until: 18.05.2033 06:33 MSK"), any());
        assertThat(currentActions()).containsExactly(ExportBot.CB_SETTINGS_OPEN);
    }

    @Test
    void previousDefaultModelButtonCannotDeselectPrivateKeyWhenServiceIsDisabled() {
        serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var selected = vault.activeProfile(OWNER).orElseThrow();
        callback(OWNER, "ai:keys");
        String useDefault = lastButton("ai:usebot:");
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.recurringEnabled()).thenReturn(false);
        callback(OWNER, useDefault);
        assertThat(vault.activeProfile(OWNER)).contains(selected);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("expired"), isNull());
    }

    @Test
    void paidProfileOnlyPromisesRenewalWhileRecurring() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 9, 1024)));
        when(stars.subscriptionState(OWNER)).thenReturn(
                new RecapSubscriptions.State("plan", "receipt", 1900000000, false, null, false, 1, 0),
                new RecapSubscriptions.State("plan", "receipt", 1900000000, true, null, false, 1, 0));
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith(
                "Balance: 10 tokens\n\nBalance: 9 tokens\nNext subscription renewal: 17.03.2030"), any());
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith(
                "Balance: 10 tokens\n\nBalance: 9 tokens\nAccess until: 18.05.2033"), any());
    }

    @Test
    void russianBalanceUsesTokenFormsAndOnlyShowsKnownDates() {
        serviceAccess();
        var users = (BotUserUpserter) org.springframework.test.util.ReflectionTestUtils.getField(flow, "users");
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("ru"));
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), eq("Баланс: 10 токенов"), any());
        jdbc.update("INSERT INTO recap_free VALUES(?,2000000000,30,1)", OWNER);
        for (String amount : List.of("1 токен", "2 токена", "11 токенов", "21 токен", "25 токенов")) {
            jdbc.update("UPDATE recap_free SET remaining=?", Integer.parseInt(amount.split(" ")[0]));
            callback(OWNER, "ai:pass");
            verify(messenger).sendSensitive(eq(OWNER), eq("Баланс: " + amount
                    + "\nСледующее обновление баланса: 18.05.2033 06:33 МСК"), any());
        }
    }

    @Test
    void freshProfileOnlyShowsTheBalance() {
        serviceAccess();
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), eq("Balance: 10 tokens"), any());
        assertThat(currentActions()).doesNotContain("billing:terms", "billing:support");
        callback(OWNER, "ai:keys");
        assertThat(currentActions()).containsExactly("ai:add", ExportBot.CB_SETTINGS_OPEN);
    }

    @Test
    void normalRecapOnlyOffersModesAndNavigation() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData().split(":")[1]))
                .containsExactly("summary", "back");
    }

    @Test
    void recapReplacesModeCardWithAnswerAndConversationControls() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Recap answer");
        when(messenger.tryEditMessage(eq(OWNER), eq(731), anyString(), any())).thenReturn(true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        when(messenger.tryEditSensitiveText(eq(OWNER), eq(731), eq("Recap answer"), any())).thenReturn(true);
        callback(OWNER, lastButton("ai:summary:"), 731);
        awaitAnalysisWorkers();
        verify(messenger, never()).sendAiStatusGetId(anyLong(), anyString(), any());
        verify(messenger, never()).sendSensitiveGetId(anyLong(), anyString(), any());
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditSensitiveText(eq(OWNER), eq(731), eq("Recap answer"), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData().split(":")[1]))
                .contains("another", "export").doesNotContain("otherkey", "recovermodel", "cancelrecap");
    }

    @Test
    void modelFailureKeepsRecoveryOptionsOnOriginalModeCard() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        when(messenger.tryEditMessage(eq(OWNER), eq(731), anyString(), any())).thenReturn(true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"), 731);
        awaitAnalysisWorkers();
        verify(messenger, org.mockito.Mockito.times(1)).sendSensitive(eq(OWNER), anyString(), any());
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, timeout(2000)).tryEditMessage(eq(OWNER), eq(731),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData().split(":")[1]))
                .contains("otherkey", "recovermodel", "export").doesNotContain("cancelrecap");
    }

    @Test
    void longAnswerReplacesProgressWithItsFirstPartAndPutsControlsOnTheLastPart() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String first = "x".repeat(3500);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn(first + "tail");
        when(messenger.tryEditSensitiveText(eq(OWNER), eq(731), eq(first), any())).thenReturn(true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction(), 731);
        assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
        awaitAnalysisWorkers();
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditSensitiveText(eq(OWNER), eq(731), eq(first), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard()).isEmpty();
        verify(messenger).sendSensitiveGetId(eq(OWNER), eq("tail"), keyboard.capture());
        assertThat(cardActions(keyboard.getValue())).anyMatch(action -> action.startsWith("ai:another:"));
        verify(messenger, never()).sendSensitiveGetId(eq(OWNER), eq(first), any());
    }

    @Test
    void failedTerminalEditsRetryAndSendOneRecoveryWithNoExtraModelRequest() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"), 731);
        awaitAnalysisWorkers();
        verify(messenger, timeout(12000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        assertThat(currentActions()).anyMatch(action -> action.startsWith("ai:recovermodel:"));
        verify(messenger, org.mockito.Mockito.times(4)).tryEditMessage(eq(OWNER), eq(731),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any());
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void terminalRefreshesCoalesceWhileWaitingForEachRetry() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenAnswer(call -> {
            started.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            throw new AiProviders.Failure(AiProviders.Error.CONTEXT);
        });
        var old = (java.util.concurrent.ScheduledThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
        var timer = mock(java.util.concurrent.ScheduledThreadPoolExecutor.class);
        var retries = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        org.mockito.Mockito.doAnswer(call -> {
            retries.add(call.getArgument(0, Runnable.class));
            return mock(java.util.concurrent.ScheduledFuture.class);
        }).when(timer).schedule(any(Runnable.class), org.mockito.ArgumentMatchers.anyLong(), eq(TimeUnit.SECONDS));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "deadlines", timer);
        var edits = (java.util.concurrent.ExecutorService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "recapNotices");
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"), 731);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var jobs = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(flow, "jobs");
            Object job = jobs.get(OWNER);
            assertThat(job).isNotNull();
            finish.countDown();
            awaitAnalysisWorkers();
            var retry = retries.poll(5, TimeUnit.SECONDS);
            assertThat(retry).isNotNull();
            for (int i = 0; i < 3; i++) {
                // Stage completion and status refresh may target the same already-visible card.
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(flow, "requestRecapStatus", OWNER, job);
                edits.submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertThat(retries).isEmpty();
                retry.run();
                edits.submit(() -> {}).get(5, TimeUnit.SECONDS);
                if (i < 2) {
                    retry = retries.poll(5, TimeUnit.SECONDS);
                    assertThat(retry).isNotNull();
                }
            }
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
            verify(messenger, org.mockito.Mockito.times(4)).tryEditMessage(eq(OWNER), eq(731),
                    org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any());
            verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
        } finally {
            finish.countDown();
            org.springframework.test.util.ReflectionTestUtils.setField(flow, "deadlines", old);
        }
    }

    @Test
    void briefRecapRequestsNaturalLanguageAndPreservesFactsAndLinksWithoutMarkdownNoise() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT)))
                .thenReturn("## **Decisions**\n\n\n**Team A** chose C# and https://example.org/a_b.\n\n`a ** b`");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER),
                eq("Decisions\n\nTeam A chose C# and https://example.org/a_b.\n\n`a ** b`"), any(InlineKeyboardMarkup.class));
        var instruction = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(adapter).generateRecap(any(), any(), instruction.capture(), eq(EXPORT));
        assertThat(instruction.getValue()).contains("English", "plain text", "facts", "natural", "main takeaway", "Do not list posts", "630 characters");
    }

    @Test
    void failedRecapHasDirectModelAndRepeatableProfileChoice() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        openFailedRecapChoice();
        assertThat(lastButton("ai:oncemodels:")).isNotBlank();
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData())).anyMatch(data -> data.startsWith("ai:pickrecap:"));
    }

    @Test
    void deadlineBetweenMessagesRecoversOnlyTheUnsentSuffix() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "now",
                (java.util.function.Supplier<java.time.Instant>) clock::get);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String first = "x".repeat(3500);
        String tail = "y".repeat(500);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn(first + tail);
        when(messenger.sendSensitive(OWNER, first, null)).thenAnswer(call -> {
            clock.updateAndGet(time -> time.plusSeconds(121));
            return true;
        });
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq(tail), any(InlineKeyboardMarkup.class));
        String resend = lastButton("ai:redeliver:");
        assertThat(vault.unsentAnswer(OWNER, resend.substring("ai:redeliver:".length()))).contains(tail);
        callback(OWNER, resend);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(OWNER, first, null);
        verify(messenger).sendSensitive(eq(OWNER), eq(tail), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void deadlineDuringSuccessfulLastSendDoesNotOfferDuplicateDelivery() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var sending = new CountDownLatch(1);
        var accepted = new java.util.concurrent.CompletableFuture<Boolean>();
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Last message");
        when(messenger.sendSensitive(eq(OWNER), eq("Last message"), any(InlineKeyboardMarkup.class))).thenAnswer(call -> {
            sending.countDown();
            // Telegram can acknowledge a request even after a local interrupt.
            return accepted.join();
        });
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(sending.await(3, TimeUnit.SECONDS)).isTrue();
            var deadlines = (java.util.concurrent.ScheduledThreadPoolExecutor)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
            java.util.Objects.requireNonNull(deadlines.getQueue().peek()).run();
        } finally {
            accepted.complete(true);
        }
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Continue with this export"), any());
        verify(messenger, never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("two-minute analysis limit"), any());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_recap_recovery WHERE unsent IS NOT NULL",
                Integer.class)).isZero();
    }

    @Test
    void retryAfterTelegramFailureDeliversOnlyTheUnsentPartWithoutRegeneration() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String first = "x".repeat(3500);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn(first + "tail");
        when(messenger.sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class))).thenReturn(false, true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
        awaitAnalysisWorkers();
        String resend = lastButton("ai:redeliver:");
        callback(OTHER, resend);
        callback(OWNER, resend);
        callback(OWNER, resend);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(OWNER, first, null);
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void setupAndSingleRecapRequestAreIsolatedByOwner(CapturedOutput output) {
        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, "this is not a key"))).isTrue();
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        awaitModels();
        assertThat(vault.activeProfile(OWNER)).isEmpty();
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 10, 100))
                .getStatusCode().value()).isEqualTo(200);
        selectAndProbe(OWNER);
        verifySaved(OWNER);
        assertThat(vault.activeProfile(OTHER)).isEmpty();
        var key = vault.activeProfile(OWNER).orElseThrow().credential();
        assertThatThrownBy(() -> vault.openKey(OTHER, key)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(jdbc.queryForObject("SELECT secret FROM ai_credentials", byte[].class)).isNotEqualTo(bytes(FAKE));

        when(adapter.generateRecap(any(), eq(MODEL), eq(AiAnalysis.briefInstruction("English")), eq(EXPORT)))
                .thenReturn("Recap answer");
        String export = register(EXPORT);
        callback(OTHER, "ai:export:" + export);
        callback(OWNER, "ai:export:" + export);
        String recap = lastButton("ai:summary:");
        callback(OTHER, recap);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        callback(OWNER, recap);
        callback(OWNER, recap);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Recap answer"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
        assertThat(output.getAll()).doesNotContain(FAKE, EXPORT);
    }

    @Test
    void recapOpensOneChoiceCardAndPromptsOnlyAfterChoosingCustom() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));

        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
        assertThat(lastButton("ai:summary:")).startsWith("ai:summary:");
        String custom = legacyCustomAction();
        assertThat(flow.message(message(OWNER, "unrelated text before selecting custom"))).isFalse();
        callback(OWNER, custom);
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
        callback(OWNER, custom);
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failingRecapRetriesSameRequestOnlyAfterOwnerClicksOnce(boolean custom) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String instruction = custom ? "Exact custom instruction" : AiAnalysis.briefInstruction("English");
        when(adapter.generateRecap(any(), eq(MODEL), eq(instruction), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.NETWORK)).thenReturn("Recovered");
        callback(OWNER, "ai:export:" + register(EXPORT));
        if (custom) {
            callback(OWNER, legacyCustomAction());
            assertThat(flow.message(message(OWNER, instruction))).isTrue();
        } else {
            callback(OWNER, lastButton("ai:summary:"));
        }

        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"), any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retry:");
        callback(OTHER, retry);
        verify(adapter).generateRecap(any(), eq(MODEL), eq(instruction), eq(EXPORT));
        callback(OWNER, retry);
        callback(OWNER, retry);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Recovered"), any(InlineKeyboardMarkup.class));
        verify(adapter, org.mockito.Mockito.times(2)).generateRecap(any(), eq(MODEL), eq(instruction), eq(EXPORT));
    }

    @Test
    void canRetryTheSameExportWithAnotherModelWithoutChangingDefault() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var alternate = new AiProviders.Model("alternate-fixture", 32_000, null, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(alternate));
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        when(adapter.generateRecap(any(), eq(alternate), anyString(), eq(EXPORT))).thenReturn("Alternate result");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Same fixture question"))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        callback(OWNER, lastButton("ai:recovermodel:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Choose a model"), any(InlineKeyboardMarkup.class));
        callback(OWNER, lastButton("ai:oncemodel:"));
        callback(OWNER, lastButton("ai:resume:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Alternate result"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), eq(alternate), eq("Same fixture question"), eq(EXPORT));
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo(MODEL.id());
    }

    @Test
    void oneOffModelCatalogPaginatesAndDoesNotChangeTheDefault() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        List<AiProviders.Model> models = java.util.stream.IntStream.range(0, 9)
                .mapToObj(index -> new AiProviders.Model("fixture-" + index, 30_000, java.math.BigDecimal.ZERO, null))
                .toList();
        when(adapter.listTextModels(any())).thenReturn(models);
        when(adapter.generateRecap(any(), eq(models.getLast()), anyString(), eq(EXPORT))).thenReturn("Recap");
        openFailedRecapChoice();
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Choose a model"), any(InlineKeyboardMarkup.class));
        callback(OWNER, lastButton("ai:oncepage:"));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getText())).contains("fixture-8");
        callback(OWNER, lastButton("ai:oncemodel:"));
        callback(OWNER, lastButton("ai:resume:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Recap"), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo(MODEL.id());
    }

    @Test
    void revokedCredentialCannotBeUsedToBrowseOneOffModels() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        openFailedRecapChoice();
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        vault.revokeVerification(OWNER, vault.activeProfile(OWNER).orElseThrow().credential());
        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter, never()).listTextCatalog(any());
    }

    @Test
    void recapCancelButtonIgnoresStaleJobsAndCancelsOnlyTheCurrentJob() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return "Cancelled fixture answer";
        });
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            String current = lastButton("ai:cancelrecap:");
            callback(OWNER, "ai:cancelrecap:old-job");
            assertThat(flow.canCancel(OWNER)).isTrue();
            callback(OWNER, current);
            assertThat(flow.canCancel(OWNER)).isFalse();
            callback(OWNER, current);
            release.countDown();
            awaitAnalysisWorkers();
            verify(messenger, never()).sendSensitive(eq(OWNER), eq("Cancelled fixture answer"), any(InlineKeyboardMarkup.class));
            verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        } finally {
            release.countDown();
        }
    }

    @Test
    void deadlineCancelsTheProviderCallAndKeepsTheQuestionForRetry() throws Exception {
        var ownerAlerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "ownerAlerts", ownerAlerts);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq(EXPORT)))
                .thenAnswer(call -> {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    throw new java.util.concurrent.CancellationException();
                })
                .thenReturn("Recap after timeout");
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, legacyCustomAction());
            assertThat(flow.message(message(OWNER, "Fixture question"))).isTrue();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var deadlines = (java.util.concurrent.ScheduledThreadPoolExecutor)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
            java.util.Objects.requireNonNull(deadlines.getQueue().peek()).run();

            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("The two-minute analysis limit"), any(InlineKeyboardMarkup.class));
            verify(ownerAlerts, timeout(3000)).failed(OWNER, OwnerAlerts.Fault.TIMEOUT);
            callback(OWNER, lastButton("ai:retry:"));
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Recap after timeout"), any(InlineKeyboardMarkup.class));
            verify(adapter, org.mockito.Mockito.times(2)).generateRecap(any(), eq(MODEL),
                    eq("Fixture question"), eq(EXPORT));
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancelOfPendingDurableRetryIsNotDroppedByOrdinaryFloodGate() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.activeProfile(OWNER).orElseThrow().credential(),
                "Saved question", true, MODEL);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var security = mock(BotSecurityGate.class);
        when(security.isFlooded(OWNER)).thenReturn(true);
        var handler = mock(ExportBotCommandHandler.class);
        when(handler.cancelCurrentExport(OWNER)).thenAnswer(call -> {
            cancelled.countDown();
            return null;
        });
        org.mockito.Mockito.doAnswer(call -> {
            held.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(messenger).answerCallback("hold durable retry");
        var bot = pollingBot(security, handler);
        try {
            bot.consume(List.of(pollingCallback(OWNER, "hold durable retry", "ai:large"),
                    pollingCallback(OWNER, "retry", "ai:retry:" + id)));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(pollingMessage(OWNER, "/cancel")));
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            verify(messenger, timeout(2000)).answerCallback("retry");
            verify(adapter, org.mockito.Mockito.after(200).never()).generateRecap(any(), any(), anyString(), anyString());
        } finally {
            release.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void nonRetryableRecapDoesNotRerunWhenUserTapsAnOldRetryAction() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        callback(OWNER, lastButton("ai:otherkey:").replace("otherkey", "retry"));
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter).generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT));
    }

    @Test
    void firstDeliveryIsCheckpointedBeforeSendingAndCanResumeFromOriginalFile() throws Exception {
        var passes = paidAccess();
        String export = register(EXPORT);
        String first = "a".repeat(3500);
        when(passes.generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any())).thenReturn(first + "tail");
        var observed = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(messenger.sendSensitive(OWNER, first, null)).thenAnswer(call -> {
            observed.add(savedTail(export));
            return true;
        });
        when(messenger.sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class))).thenAnswer(call -> {
            observed.add(savedTail(export));
            throw new IllegalStateException("transport interrupted before failure handling");
        }).thenReturn(true);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
        awaitAnalysisWorkers();
        assertThat(observed).containsExactly(first + "tail", "tail");
        assertThat(savedTail(export)).isEqualTo("tail");
        flow.clearCancelledFlow(OWNER);
        when(passes.access(OWNER)).thenReturn(Optional.empty());
        callback(OWNER, "ai:export:" + export);
        assertThat(currentActions()).noneMatch(a -> a.startsWith("ai:summary:") || a.startsWith("ai:retry:"));
        callback(OWNER, lastButton("ai:redeliver:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(OWNER, first, null);
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class));
        verify(passes).generate(eq(OWNER), eq("paid"), anyString(), eq(EXPORT), any());
        assertThat(savedTail(export)).isEmpty();
    }

    private String savedTail(String export) {
        return jdbc.queryForList("SELECT id FROM ai_recap_recovery WHERE export_id=? AND unsent IS NOT NULL",
                String.class, export).stream().findFirst().flatMap(id -> vault.unsentAnswer(OWNER, id)).orElse("");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void originalDocumentCanRecoverPaidAnswerAfterOfferExpiresButCannotRedownload(boolean prepared) throws Exception {
        String id = prepared ? vault.prepareOffer(OWNER, bytes(EXPORT).length)
                : vault.offer(OWNER, 10, bytes(EXPORT).length);
        if (prepared) vault.bindOffer(OWNER, id, 10);
        vault.materialize(OWNER, id, 10, bytes(EXPORT));
        String delivery = vault.rememberRecap(OWNER, id, new AiVault.Credential("managed", "daily", true),
                "Saved question", false, MODEL, "Saved answer");
        jdbc.update("UPDATE ai_export_offers SET expires_at=0");
        vault.purgeExpired();
        callbackForDocument(OWNER, "ai:offer:" + id, "old-file");
        assertThat(lastButton("ai:redeliver:")).isEqualTo("ai:redeliver:" + delivery);
        callback(OWNER, "ai:redeliver:" + delivery);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class));
        callbackForDocument(OWNER, "ai:offer:" + id, "old-file");
        verify(messenger, never()).readExportDocument(anyString(), anyInt());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void legacyRegenerateActionCannotOverwriteAnUndeliveredAnswer() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Saved question", true, MODEL, "Paid answer");
        callback(OWNER, "ai:retry:" + id);
        awaitAnalysisWorkers();
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        assertThat(lastButton("ai:redeliver:")).isEqualTo("ai:redeliver:" + id);
        assertThat(vault.unsentAnswer(OWNER, id)).contains("Paid answer");
    }

    @Test
    void exhaustedFreeUserCanReturnFromKeySetupWithoutLosingTheirFile() {
        var passes = paidAccess();
        when(passes.access(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("daily", 0, 0, 1024)));
        String export = "ai:export:" + register(EXPORT);
        callback(OWNER, export);
        callback(OWNER, lastButton("ai:pickrecap:"));
        callback(OWNER, "ai:add");
        callback(OWNER, lastButton("ai:cancelkey:"));
        assertThat(currentActions()).contains(export);
    }

    @Test
    void failedTelegramDeliveryOffersRetryInsteadOfFollowup() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenReturn("Fixture answer");
        when(messenger.sendSensitive(eq(OWNER), eq("Fixture answer"), any(InlineKeyboardMarkup.class))).thenReturn(false);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("Telegram didn’t confirm delivery"), any(InlineKeyboardMarkup.class));
        assertThat(lastButton("ai:redeliver:")).startsWith("ai:redeliver:");
        assertThat(currentActions()).noneMatch(a -> a.startsWith("ai:retry:") || a.startsWith("ai:otherkey:")
                || a.startsWith("ai:recovermodel:"));
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("Continue with this export"), any());
    }

    @Test
    void shorterExportPreservesSourceAndResumesOriginalQuestion() throws Exception {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, "30d",
                "2026-01-01T00:00:00Z", "2026-01-31T00:00:00Z", "include", "exclude", true, null);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(source));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        callback(OWNER, "ai:export:" + id);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Fixture question"))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        String smaller = lastButton("ai:smaller:");
        String recovery = smaller.split(":")[2];
        callback(OTHER, smaller);
        verify(producer, never()).enqueueShorter(anyLong(), anyLong(), any());
        callback(OWNER, smaller);
        assertThat(lastButton(smaller + ":7d")).isEqualTo(smaller + ":7d");
        callback(OWNER, smaller + ":30d");
        verify(producer, never()).enqueueShorter(anyLong(), anyLong(), any());
        var next = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, "7d",
                "2026-01-24T00:00:00", "2026-01-31T00:00:00", "include", "exclude", true, recovery);
        when(producer.enqueueShorter(OWNER, OWNER, next)).thenReturn("synthetic_job");
        when(messenger.sendWithKeyboardGetId(eq(OWNER), anyString(), any())).thenReturn(51);
        when(producer.storeQueueMsgId("synthetic_job", OWNER, 51)).thenReturn(true);
        callback(OWNER, smaller + ":7d");
        verify(producer).enqueueShorter(OWNER, OWNER, next);
        verify(producer).storeQueueMsgId("synthetic_job", OWNER, 51);
        verify(messenger).sendWithKeyboardGetId(eq(OWNER), anyString(), org.mockito.ArgumentMatchers.argThat(keyboard ->
                keyboard.getKeyboard().getFirst().getFirst().getCallbackData().equals("cancel_export:synthetic_job")));
        vault.rememberRecap(OWNER, id, vault.activeProfile(OWNER).orElseThrow().credential(),
                "Later parent question", false, MODEL);
        String shortExport = register("Short fixture");
        when(sources.lookup(OWNER, shortExport)).thenReturn(Optional.of(next));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq("Short fixture")))
                .thenReturn("Expected fixture answer");
        callback(OWNER, "ai:export:" + shortExport);
        callback(OWNER, lastButton("ai:resume:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Expected fixture answer"), any(InlineKeyboardMarkup.class));
        awaitAnalysisWorkers();
        assertThat(savedTail(shortExport)).isEmpty();
    }

    @Test
    void cancelKeyButtonOnlyCancelsItsOwnPrompt() {
        beginSetup(OWNER);
        String old = lastButton("ai:cancelkey:");
        beginSetup(OWNER);
        String current = lastButton("ai:cancelkey:");
        callback(OTHER, current);
        callback(OWNER, old);
        callback(OWNER, current);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(adapter, never()).listTextCatalog(any());
        verify(adapter, never()).listTextModels(any());
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void shorterExportAcceptsDateOnlySourceBounds() {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, null,
                "2026-01-01", "2026-01-31", null, null, true, null);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(source));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));

        callback(OWNER, "ai:export:" + id);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Fixture question"))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        String smaller = lastButton("ai:smaller:");
        callback(OWNER, smaller);
        var expected = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, "7d",
                "2026-01-24T23:59:59", "2026-01-31T23:59:59", null, null, true, smaller.split(":")[2]);
        when(producer.enqueueShorter(OWNER, OWNER, expected)).thenReturn("synthetic_job");

        callback(OWNER, smaller + ":7d");

        verify(producer).enqueueShorter(OWNER, OWNER, expected);
    }

    @Test
    void allHistoryCanBeShortenedAndFailedQueueReferenceIsFinalized() {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(
                new com.tcleaner.ai.AiShorterExportService.Metadata(-123L, null, null, null,
                        null, null, null, null, null, false, null)));
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        when(producer.enqueueShorter(eq(OWNER), eq(OWNER), any())).thenReturn("failed_ref_fixture");
        when(messenger.sendWithKeyboardGetId(eq(OWNER), anyString(), any())).thenReturn(51);

        callback(OWNER, "ai:export:" + id);
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        String smaller = lastButton("ai:smaller:");
        callback(OWNER, smaller);
        callback(OWNER, lastButton(smaller + ":30d"));

        var metadata = org.mockito.ArgumentCaptor.forClass(com.tcleaner.ai.AiShorterExportService.Metadata.class);
        verify(producer).enqueueShorter(eq(OWNER), eq(OWNER), metadata.capture());
        var bounds = metadata.getValue();
        assertThat(java.time.Duration.between(java.time.LocalDateTime.parse(bounds.fromDate()),
                java.time.LocalDateTime.parse(bounds.toDate()))).isEqualTo(java.time.Duration.ofDays(30));
        verify(producer).markQueueMessageRefFinal("failed_ref_fixture", true);
    }

    @Test
    void olderShortenedExportRequiresPremiumOnTheSameCard() throws Exception {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(
                new com.tcleaner.ai.AiShorterExportService.Metadata(-123L, null, null, null,
                        null, null, "2020-01-31T12:00:00", null, null, false, null)));
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));
        when(producer.historyLocked(OWNER)).thenReturn(true);
        when(producer.requiresPremium(OWNER, "2020-01-30T12:00:00")).thenReturn(true);
        callback(OWNER, "ai:export:" + id);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String smaller = lastButton("ai:smaller:");
        callback(OWNER, smaller, 61);
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(61), anyString(), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().getFirst().getFirst().getText()).startsWith("🔒");
        callback(OWNER, lastEditedButton(61, smaller + ":24h"), 61);
        assertThat(lastEditedButton(61, BotKeyboards.SETTINGS_BACK)).isEqualTo(BotKeyboards.SETTINGS_BACK);
        verify(producer, never()).enqueueShorter(anyLong(), anyLong(), any());
    }

    @Test
    void shortenedWindowUsesExactDurationAndFormatsOffsetsAsUtcSeconds() {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(
                new com.tcleaner.ai.AiShorterExportService.Metadata(-123L, null, 50, 20, null,
                        "2026-01-30T00:00:00", "2026-01-31T03:00:00.500+02:00", null, null, false, null)));
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));

        callback(OWNER, "ai:export:" + id);
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        String smaller = lastButton("ai:smaller:");
        callback(OWNER, smaller);
        assertThat(lastButton(smaller + ":24h")).isEqualTo(smaller + ":24h");
        callback(OWNER, smaller + ":24h");
        verify(producer).enqueueShorter(OWNER, OWNER, new com.tcleaner.ai.AiShorterExportService.Metadata(
                -123L, null, 50, 20, "24h", "2026-01-30T01:00:00", "2026-01-31T01:00:00",
                null, null, false, smaller.split(":")[2]));
    }

    @Test
    void invalidShorterExportDateMetadataOmitsShorterAction() {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, null,
                "not-a-date", "also-not-a-date", null, null, true, null);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(source));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.CONTEXT));

        callback(OWNER, "ai:export:" + id);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Fixture question"))).isTrue();

        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This export does not fit"), any(InlineKeyboardMarkup.class));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData()).filter(java.util.Objects::nonNull)
                .noneMatch(data -> data.startsWith("ai:smaller:"))).isTrue();
    }

    @Test
    void canChooseDefaultWithButtonsWithoutAnotherProbe() {
        var registry = (AiProviders) org.springframework.test.util.ReflectionTestUtils.getField(flow, "providers");
        when(registry.get("minimax")).thenReturn(adapter);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OWNER, "minimax", bytes(REPLACEMENT), MODEL);
        callback(OWNER, "ai:keys");
        String choose = lastButton("ai:default:minimax:");
        callback(OTHER, choose);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().provider()).isEqualTo("openai");
        callback(OWNER, choose);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().provider()).isEqualTo("minimax");
        String stale = lastButton("ai:default:openai:");
        vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
        callback(OWNER, stale);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().provider()).isEqualTo("minimax");
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void continuationSurvivesCancellingQueuedFollowUp() throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        String follow = lastButton("ai:another:");
        callback(OWNER, follow, 901);
        assertThat(flow.message(message(OWNER, "Follow-up to cancel"))).isTrue();
        assertThat(quota.pending()).hasSize(1);
        assertThat(flow.stopAnalysis(OWNER)).isEqualTo(BotAiFlow.CancelNotice.QUEUED);
        callback(OWNER, follow, 901);
        assertThat(flow.message(message(OWNER, "Try again"))).isTrue();
        assertThat(quota.pending()).hasSize(1);
    }

    @Test
    void lastPartRejectsCancellationDuringSend() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Final visible answer");
        var cancellation = new java.util.concurrent.atomic.AtomicReference<BotAiFlow.CancelNotice>();
        when(messenger.sendSensitiveGetId(eq(OWNER), eq("Final visible answer"), any())).thenAnswer(call -> {
            cancellation.set(flow.stopAnalysis(OWNER));
            return 901;
        });
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
        assertThat(cancellation.get()).isNull();
    }

    @Test
    void databaseFailureAfterTelegramAckDoesNotOfferFullAnswerAgain() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Final visible answer");
        String export = register(EXPORT);
        jdbc.execute("""
                CREATE TRIGGER review_fail_last_ack BEFORE UPDATE OF unsent ON ai_recap_recovery
                WHEN NEW.unsent IS NULL BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END
                """);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).sendSensitiveGetId(eq(OWNER), eq("Final visible answer"), any());
        var pending = vault.pendingDelivery(OWNER, export);
        assertThat(pending.flatMap(id -> vault.unsentAnswer(OWNER, id))).isEmpty();
        jdbc.execute("DROP TRIGGER review_fail_last_ack");
        flow.retryReceipts();
        assertThat(vault.pendingDelivery(OWNER, export)).isEmpty();
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
    }

    @Test
    void simultaneousJournalAndSettlementFailureBlocksReplayingAcknowledgedText() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Visible answer");
        jdbc.execute("""
                CREATE TRIGGER reject_receipt BEFORE INSERT ON ai_delivery_receipts
                BEGIN SELECT RAISE(ABORT, 'fixture journal unavailable'); END
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_ack BEFORE UPDATE OF unsent ON ai_recap_recovery
                BEGIN SELECT RAISE(ABORT, 'fixture settlement unavailable'); END
                """);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String id = vault.pendingDelivery(OWNER, export).orElseThrow();
        assertThat(vault.hasReceipt(OWNER + 1, id)).isFalse();
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        flow.retryReceipts();
        assertThat(vault.receipts()).hasSize(1);
        jdbc.execute("DROP TRIGGER reject_ack");
        flow.retryReceipts();
        assertThat(vault.receipts()).isEmpty();
        assertThat(vault.pendingDelivery(OWNER, export)).isEmpty();
        verify(messenger).sendSensitiveGetId(eq(OWNER), eq("Visible answer"), any());
    }

    @Test
    void doubleFailureSurvivesRestartForCompleteAnswer() throws Exception {
        doubleFailureSurvivesRestart("Visible answer", null);
    }

    @Test
    void doubleFailureSurvivesRestartForPartialAnswer() throws Exception {
        doubleFailureSurvivesRestart("x".repeat(3500) + "Remaining tail", "Remaining tail");
    }

    private void doubleFailureSurvivesRestart(String answer, String tail) throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn(answer);
        jdbc.execute("""
                CREATE TRIGGER reject_receipt BEFORE INSERT ON ai_delivery_receipts
                BEGIN SELECT RAISE(ABORT, 'fixture journal unavailable'); END
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_ack BEFORE UPDATE OF unsent ON ai_recap_recovery
                BEGIN SELECT RAISE(ABORT, 'fixture settlement unavailable'); END
                """);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
        awaitAnalysisWorkers();
        String id = vault.pendingDelivery(OWNER, export).orElseThrow();
        flow.shutdown();
        var process = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ReceiptRestartProbe.class.getName(), temp.resolve("ai.db").toString(), masterKey, id)
                .redirectErrorStream(true).start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8)).isZero();
        vault = new AiVault(jdbc, masterKey, "");
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(anyLong())).thenReturn(Optional.of("en"));
        flow = new BotAiFlow(vault, mock(AiProviders.class), messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), users);
        assertThat(vault.hasReceipt(OWNER, id)).isTrue();
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        assertThat(vault.hasReceipt(OWNER, id)).isTrue();
        jdbc.execute("DROP TRIGGER reject_ack");
        flow.retryReceipts();
        assertThat(vault.receipts()).isEmpty();
        if (tail == null) {
            assertThat(vault.pendingDelivery(OWNER, export)).isEmpty();
        } else {
            assertThat(vault.unsentAnswer(OWNER, id)).contains(tail);
            callback(OWNER, "ai:redeliver:" + id);
            awaitAnalysisWorkers();
            verify(messenger).sendSensitiveGetId(eq(OWNER), eq(tail), any());
        }
        verify(messenger).sendSensitiveGetId(eq(OWNER), eq(answer.substring(0, Math.min(3500, answer.length()))), any());
    }

    @Test
    void olderAnswerCanStillAskAgainAfterCancellingPersonalRequest() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        String id = vault.rememberRecap(OWNER, export, vault.credentials(OWNER).getFirst(),
                "Initial recap", false, MODEL);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenAnswer(call -> {
            started.countDown();
            finish.await(5, TimeUnit.SECONDS);
            return "Cancelled";
        });
        callback(OWNER, "ai:another:" + id, 42);
        try {
            assertThat(flow.message(message(OWNER, "Question"))).isTrue();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(flow.stopAnalysis(OWNER)).isNotNull();
        } finally {
            finish.countDown();
        }
        awaitAnalysisWorkers();
        callback(OWNER, "ai:another:" + id, 42);
        verify(messenger, org.mockito.Mockito.times(2)).askSensitiveReply(eq(OWNER), anyString());
        verify(messenger, never()).removeInlineKeyboard(OWNER, 42);
    }

    @Test
    void receiptWriteFailureStillSettlesTheDeliveredAnswer() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Already received");
        jdbc.execute("""
                CREATE TRIGGER reject_receipt BEFORE INSERT ON ai_delivery_receipts
                BEGIN SELECT RAISE(ABORT, 'fixture journal unavailable'); END
                """);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        assertThat(vault.pendingDelivery(OWNER, export)).isEmpty();
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
    }

    @Test
    void retryAfterFailedKeyboardBindingKeepsThePreviousReference() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        vault.rememberAnswerMessage(OWNER, export, 888);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("New answer");
        jdbc.execute("""
                CREATE TRIGGER reject_binding BEFORE UPDATE OF answer_message_id ON ai_exports
                BEGIN SELECT RAISE(ABORT, 'fixture binding unavailable'); END
                """);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        jdbc.execute("DROP TRIGGER reject_binding");
        flow.retryReceipts();
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
        verify(messenger).removeInlineKeyboard(OWNER, 888);
    }

    @Test
    void keyboardCleanupRetriesOnlyThePreviousMessage() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        vault.rememberAnswerMessage(OWNER, export, 811);
        when(messenger.removeInlineKeyboard(OWNER, 811)).thenReturn(false, false, true);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("New answer");
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        assertThat(vault.pendingKeyboards()).containsExactly(new AiVault.Keyboard(OWNER, 811));
        flow.retryReceipts();
        flow.retryReceipts();
        assertThat(vault.pendingKeyboards()).isEmpty();
        verify(messenger, never()).removeInlineKeyboard(OWNER, 901);
    }

    @Test
    void retryAfterCommittedServiceDeliveryDoesNotSettleTwice() throws Exception {
        serviceAccess();
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        String id = lastButton("ai:another:").substring("ai:another:".length());
        vault.saveReceipt(new AiVault.Receipt(OWNER, id, 0, 901, 0));
        flow.retryReceipts();
        assertThat(vault.receipts()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isOne();
        verify(messenger, never()).removeInlineKeyboard(OWNER, 901);
    }

    @Test
    void delayedPartialAcknowledgementPreservesOnlyUndeliveredText() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        String id = vault.rememberRecap(OWNER, export, vault.credentials(OWNER).getFirst(),
                "Question", false, MODEL, "Sent🌿tail");
        var receipt = new AiVault.Receipt(OWNER, id, 4, 701, 700);
        vault.saveReceipt(receipt);
        callback(OWNER, "ai:export:" + export);
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        flow.retryReceipts();
        assertThat(vault.unsentAnswer(OWNER, id)).contains("tail");
        verify(messenger).deleteSensitiveMessage(OWNER, 700);
        vault.saveReceipt(receipt);
        flow.retryReceipts();
        assertThat(vault.unsentAnswer(OWNER, id)).contains("tail");
        vault.saveReceipt(receipt);
        vault.forgetRecap(OWNER, id);
        flow.retryReceipts();
        assertThat(vault.receipts()).isEmpty();
    }

    @Test
    void followUpUsesTheSameExportAndMovesControlsToEachNewAnswer() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT)))
                .thenReturn("First answer", "Follow-up answer", "Third answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String follow = lastButton("ai:another:");
        callback(OWNER, "ai:keys");
        callback(OWNER, follow, 901);
        verify(messenger).askSensitiveReply(eq(OWNER), org.mockito.ArgumentMatchers.contains("question about the recap"));
        verify(messenger, never()).removeInlineKeyboard(OWNER, 901);
        assertThat(flow.message(message(OWNER, "Second fixture question"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).removeInlineKeyboard(OWNER, 901);
        verify(adapter).generateRecap(any(), any(), eq("Second fixture question"), eq(EXPORT));

        callback(OWNER, lastButton("ai:another:"), 902);
        assertThat(flow.message(message(OWNER, "Third fixture question"))).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).removeInlineKeyboard(OWNER, 902);
        verify(adapter).generateRecap(any(), any(), eq("Third fixture question"), eq(EXPORT));
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).sendSensitiveGetId(eq(OWNER), eq("Third answer"), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData().split(":")[1]))
                .containsExactly("another", "export", "pass");
        verify(messenger, never()).removeInlineKeyboard(OWNER, 903);
    }

    @Test
    void startingAgainFromAnAnswerMovesTheKeyboardAfterSuccessfulDelivery() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Recap", "New recap");
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String back = lastButton("ai:export:");
        assertThat(back).isEqualTo("ai:export:" + export + ":answer");
        callback(OWNER, back, 901);
        verify(messenger, never()).removeInlineKeyboard(OWNER, 901);
        verify(messenger, never()).tryEditMessageWithOutcome(eq(OWNER), eq(901), anyString(), any());
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).removeInlineKeyboard(OWNER, 901);
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(902);
    }

    @Test
    void returningFromAnOlderAnswerRecordsItsMessageForTheNextRecap() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        String continuation = vault.rememberRecap(OWNER, export, vault.credentials(OWNER).getFirst(),
                "Initial recap", false, MODEL);
        var previous = message(OWNER, "Already delivered");
        int previousId = previous.getMessageId();
        when(previous.getReplyMarkup()).thenReturn(InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder().text("Another question")
                        .callbackData("ai:another:" + continuation).build())).build());
        callback(previous, "ai:export:" + export);
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(previousId);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Recap after upgrade");
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(messenger).removeInlineKeyboard(OWNER, previousId);
        verify(messenger, never()).tryEditMessageWithOutcome(eq(OWNER), eq(previousId), anyString(), any());
    }

    @Test
    void navigationPreservesAnAnswerDeliveredAfterItsSnapshotExpires() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenAnswer(call -> {
            jdbc.update("DELETE FROM ai_exports WHERE owner=? AND id=?", OWNER, export);
            return "Answer after expiration";
        });
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        assertThat(currentActions()).containsExactly("ai:export:" + export + ":answer", "ai:pass:answer");
        callback(OWNER, lastButton("ai:pass:"), 901);
        callback(OWNER, "ai:export:" + export + ":answer", 901);
        verify(messenger, never()).tryEditMessageWithOutcome(eq(OWNER), eq(901), anyString(), any());
    }

    @Test
    void rejectedAdmissionLeavesTheQuestionPromptAvailableForRetry() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Initial recap", false, MODEL);
        callback(OWNER, "ai:another:" + id, 42);
        var question = message(OWNER, "Please retry this question");
        assertThat(flow.message(question, new BotWorkAdmission() {
            @Override
            public <T> T start(java.util.function.Supplier<T> action) {
                return null;
            }
        })).isTrue();
        verify(messenger, never()).deleteSensitiveMessage(OWNER, 99);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("New answer");
        assertThat(flow.message(question)).isTrue();
        awaitAnalysisWorkers();
        verify(messenger).deleteSensitiveMessage(OWNER, 99);
        verify(adapter).generateRecap(any(), any(), eq("Please retry this question"), eq(EXPORT));
    }

    @Test
    void fallbackAcknowledgesDeliveryBeforeCleaningUpTheOldStatus() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Answer");
        when(messenger.deleteSensitiveMessage(OWNER, 731)).thenAnswer(call -> {
            assertThat(vault.pendingDelivery(OWNER, export)).isEmpty();
            return false;
        });
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"), 731);
        awaitAnalysisWorkers();
        verify(messenger).removeInlineKeyboard(OWNER, 731);
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
    }

    @Test
    void failedSecretMessageDeletionNeverValidatesOrSavesTheKey() {
        when(messenger.deleteSensitiveMessage(eq(OWNER), eq(10))).thenReturn(false);
        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("I could not delete the key message"), any(InlineKeyboardMarkup.class));
        verify(adapter, never()).listTextCatalog(any());
        verify(adapter, never()).listTextModels(any());
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void failedCustomReplyDeliveryKeepsTheOriginalChoiceCardUsable() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(0, 99);
        callback(OWNER, "ai:export:" + register(EXPORT));
        String custom = legacyCustomAction();
        callback(OWNER, custom);
        assertThat(flow.message(message(OWNER, "not a valid reply after delivery failed"))).isFalse();
        callback(OWNER, custom);
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fresh request"), eq(EXPORT)))
                .thenReturn("Delivered");
        assertThat(flow.message(message(OWNER, "Fresh request"))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Delivered"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void cancellationStopsAFailedRequestFromOfferingRetry() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            started.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            throw new AiProviders.Failure(AiProviders.Error.NETWORK);
        });
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(cancelFlow(flow, OWNER)).isTrue();
        } finally {
            finish.countDown();
        }
        awaitAnalysisWorkers();
        assertThatThrownBy(() -> lastButton("ai:retry:")).isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void failureOffersRecoveryWithoutReplacingNewerRecapSelection() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            started.countDown();
            assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
            throw new AiProviders.Failure(AiProviders.Error.NETWORK);
        });
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            callback(OWNER, "ai:export:" + register("New synthetic export"));
        } finally {
            finish.countDown();
        }
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"), any(InlineKeyboardMarkup.class));
        assertThat(lastButton("ai:retry:")).startsWith("ai:retry:");
        callback(OWNER, legacyCustomAction());
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void policyDenialExplainsTheRefusalAndKeepsTheVerifiedProfile() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.POLICY))
                .thenReturn("Allowed recap");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider blocked this request"), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER)).isPresent();

        awaitAnalysisWorkers();
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Allowed recap"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void emptyProviderResponseOffersRecoveryIndependentOfInteractiveFlow() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.RESPONSE));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider returned"), any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retry:");
        flow.invalidateCurrentFlow(OWNER);
        assertThat(flow.clearCancelledFlow(OWNER)).isFalse();
        callback(OTHER, retry);
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void manualRetryDoesNotSendIfTheModelOrCredentialHasChanged() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(AiProviders.Error.NETWORK));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"),
                any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retry:");

        var other = new AiProviders.Model("another-fixture", 28_000, null, null);
        vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), other);
        callback(OWNER, retry);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("🔑 Different key"),
                any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void invalidReplacementLeavesOldKeyAndDeleteRevokesIt(CapturedOutput output) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.listTextModels(any())).thenThrow(new AiProviders.Failure(AiProviders.Error.AUTH));
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider refused"), isNull());
        var old = vault.credentials(OWNER).getFirst();
        assertThat(vault.openKey(OWNER, old)).isEqualTo(bytes(FAKE));
        callback(OTHER, "ai:remove:openai:" + old.revision());
        assertThat(vault.openKey(OWNER, old)).isEqualTo(bytes(FAKE));
        callback(OWNER, "ai:remove:openai:" + old.revision());
        callback(OWNER, lastButton("ai:delete:"));
        assertThatThrownBy(() -> vault.openKey(OWNER, old)).isInstanceOf(AiVault.Unavailable.class);
        assertThat(output.getAll()).doesNotContain(FAKE, REPLACEMENT);
    }

    @Test
    void transientCatalogFailureRetriesTheSealedCandidateWithoutAnotherKeyMessage() {
        var calls = new AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            if (calls.getAndIncrement() == 0) {
                throw new AiProviders.Failure(AiProviders.Error.NETWORK);
            }
            return new AiProviders.CatalogResult(List.of(MODEL), AiProviders.CatalogState.AVAILABLE);
        }).when(adapter).listTextCatalog(any(byte[].class));

        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"),
                any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retrymodels:");
        verify(messenger, org.mockito.Mockito.times(1)).askSensitiveReply(eq(OWNER), anyString());

        callback(OWNER, retry);
        callback(OWNER, retry);
        awaitModels();
        assertThat(calls.get()).isEqualTo(2);
        selectAndProbe(OWNER);
        verifySaved(OWNER);
        assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst())).isEqualTo(bytes(FAKE));
        verify(messenger, org.mockito.Mockito.times(1)).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void oldResumeButtonCannotUseNewlySelectedModel() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var alternate = new AiProviders.Model("another-fixture", 28000, null, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(alternate));
        openFailedRecapChoice();
        String oldResume = lastButton("ai:resume:");
        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Choose a model"), any());
        callback(OWNER, lastButton("ai:oncemodel:"));
        callback(OWNER, oldResume);
        verify(adapter, org.mockito.Mockito.after(300).never()).generateRecap(any(), any(), anyString(), anyString());
        when(adapter.generateRecap(any(), eq(alternate), anyString(), eq(EXPORT))).thenReturn("OK");
        callback(OWNER, lastButton("ai:resume:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("OK"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void keyDeletionRequiresASecondTapOnTheCurrentConfirmation() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:keys", 712);
        String remove = lastEditedButton(712, "ai:remove:");
        callback(OWNER, remove, 712);
        assertThat(vault.activeProfile(OWNER)).isPresent();
        String confirm = lastEditedButton(712, "ai:delete:");
        callback(OWNER, lastEditedButton(712, "ai:keys"), 712);
        callback(OWNER, confirm, 712);
        assertThat(vault.activeProfile(OWNER)).isPresent();
        callback(OWNER, remove, 712);
        callback(OTHER, lastEditedButton(712, "ai:delete:"), 712);
        assertThat(vault.activeProfile(OWNER)).isPresent();
        callback(OWNER, lastEditedButton(712, "ai:delete:"), 712);
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void cancelledSnapshotEndsTheLoadingCardAndRejectsLateClicks() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        org.mockito.Mockito.doReturn(717).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(messenger.readExportDocument(eq("snapshot"), anyInt())).thenAnswer(call -> {
            started.countDown();
            release.await(3, TimeUnit.SECONDS);
            return bytes(EXPORT);
        });
        try {
            openOfferedDocument(OWNER, "snapshot");
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            var card = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
            verify(messenger).sendAiStatusGetId(eq(OWNER), anyString(), card.capture());
            String stop = card.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
            callback(OWNER, "ai:stopload:obsolete", 717);
            verify(messenger, never()).tryEditMessageWithoutKeyboardWithOutcome(eq(OWNER), eq(717), anyString());
            callback(OWNER, stop, 717);
            callback(OWNER, stop, 717);
            verify(messenger).tryEditMessageWithoutKeyboardWithOutcome(eq(OWNER), eq(717), anyString());
            verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
            assertThat(flow.isInteractive(OWNER)).isFalse();
        } finally {
            release.countDown();
        }
    }

    @Test
    void exhaustedExtendedProbeDoesNotOfferAnotherPaidRetryOfItself() {
        var limit = new AiProviders.Failure(AiProviders.Error.OUTPUT_LIMIT);
        org.mockito.Mockito.doThrow(limit).when(adapter).probeRecap(any(), eq(MODEL));
        org.mockito.Mockito.doThrow(limit).when(adapter).probeExtendedRecap(any(), eq(MODEL));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        selectAndProbe(OWNER);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("output limit"), any(InlineKeyboardMarkup.class));
        String longer = lastButton("ai:extended:");
        callback(OWNER, longer);
        verify(messenger, timeout(2000).times(2)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("output limit"), any(InlineKeyboardMarkup.class));
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData().split(":")[1])).containsExactly("backmodels", "cancelkey");
        callback(OWNER, longer);
        callback(OWNER, lastButton("ai:backmodels:"));
        assertThat(lastButton("ai:model:")).endsWith(":0");
        verify(adapter).probeExtendedRecap(any(), any());
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void missingCurrentModelAndFailedSearchPromptLeaveTheCatalogUsable() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var paid = new AiProviders.Model("different", 10000, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO);
        when(adapter.listTextModels(any())).thenReturn(List.of(paid));
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:configure:"));
        awaitModels();
        callback(OWNER, lastButton("ai:position:"));
        callback(OWNER, lastButton("ai:current:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("model is unavailable"), isNull());
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(0);
        callback(OWNER, lastButton("ai:search:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("this export is unavailable"), isNull());
        callback(OWNER, lastButton("ai:free:"));
        callback(OWNER, lastButton("ai:all:"));
        callback(OWNER, lastButton("ai:model:"));
        assertThat(lastButton("ai:probe:")).isNotBlank();
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void cancellingQueuedRedeliveryKeepsTheAnswerUntilSuccessfulDelivery() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Original question", true, MODEL, "Saved answer");
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var occupied = new CountDownLatch(2);
        var resume = new java.util.concurrent.CompletableFuture<Void>();
        try {
            for (int i = 0; i < 2; i++) {
                requests.execute(() -> {
                    occupied.countDown();
                    resume.join();
                });
            }
            assertThat(occupied.await(3, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:redeliver:" + id);
            assertThat(flow.stopAnalysis(OWNER)).isEqualTo(BotAiFlow.CancelNotice.QUEUED);
            assertThat(vault.unsentAnswer(OWNER, id)).contains("Saved answer");
        } finally {
            resume.complete(null);
        }
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        callback(OWNER, "ai:redeliver:" + id);
        callback(OWNER, "ai:retry:" + id);
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class));
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void cancelledRedeliveryResumesAfterLastAcknowledgedPart() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String first = "x".repeat(3500);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Original question", true, MODEL, first + "tail");
        var sending = new CountDownLatch(1);
        var accepted = new java.util.concurrent.CompletableFuture<Boolean>();
        when(messenger.sendSensitive(OWNER, first, null)).thenAnswer(call -> {
            sending.countDown();
            return accepted.join();
        });
        try {
            callback(OWNER, "ai:redeliver:" + id);
            assertThat(sending.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(flow.stopAnalysis(OWNER)).isNotNull();
        } finally {
            accepted.complete(true);
        }
        awaitAnalysisWorkers();
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class));
        assertThat(vault.unsentAnswer(OWNER, id)).contains("tail");
        callback(OWNER, "ai:redeliver:" + id);
        awaitAnalysisWorkers();
        assertThat(vault.unsentAnswer(OWNER, id)).isEmpty();
        verify(messenger).sendSensitive(OWNER, first, null);
        verify(messenger).sendSensitive(eq(OWNER), eq("tail"), any(InlineKeyboardMarkup.class));
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void redeliverySurvivesAnotherFailureAndCredentialRemoval() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var credential = vault.credentials(OWNER).getFirst();
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Saved answer");
        when(messenger.sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class))).thenReturn(false, false, true);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        String original = lastButton("ai:redeliver:");
        vault.delete(OWNER, credential.provider(), credential.revision());
        callback(OWNER, original);
        awaitAnalysisWorkers();
        String next = lastButton("ai:redeliver:");
        assertThat(next).isNotEqualTo(original);
        callback(OWNER, original);
        callback(OWNER, next);
        awaitAnalysisWorkers();
        verify(messenger, org.mockito.Mockito.times(3)).sendSensitive(eq(OWNER), eq("Saved answer"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
    }

    @Test
    void extendedProbeRequiresNewConsentAndCannotReplayTheShortCheck() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER).orElseThrow();
        org.mockito.Mockito.doThrow(new AiProviders.Failure(AiProviders.Error.OUTPUT_LIMIT))
                .when(adapter).probeRecap(any(), eq(MODEL));
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("128 output tokens"), any());
        String shortCheck = lastButton("ai:probe:");
        callback(OWNER, shortCheck);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("output limit"), any(InlineKeyboardMarkup.class));
        String longer = lastButton("ai:extended:");
        assertThat(lastMarkup().getKeyboard().getFirst().getFirst().getText()).contains("1024", "cost");
        callback(OWNER, shortCheck);
        verify(adapter, never()).probeExtendedRecap(any(), any());
        assertThat(vault.activeProfile(OWNER)).contains(original);
        callback(OWNER, longer);
        callback(OWNER, longer);
        verifySaved(OWNER);
        verify(adapter).probeRecap(any(), eq(MODEL));
        verify(adapter).probeExtendedRecap(any(), eq(MODEL));
        assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst())).isEqualTo(bytes(REPLACEMENT));
    }

    @Test
    void delayedTapOnFailedProbeCannotTriggerASecondBillableCall() {
        org.mockito.Mockito.doThrow(new AiProviders.Failure(AiProviders.Error.NETWORK))
                .when(adapter).probeRecap(any(), eq(MODEL));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));
        String probe = lastButton("ai:probe:");
        callback(OWNER, probe);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"),
                any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retryprobe:");
        callback(OWNER, probe);
        verify(adapter, org.mockito.Mockito.after(300).times(1)).probeRecap(any(), any());
        callback(OWNER, retry);
        verify(adapter, timeout(2000).times(2)).probeRecap(any(), any());
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(lastButton("ai:retryprobe:")).isNotEqualTo(retry));
        callback(OWNER, retry);
        verify(adapter, org.mockito.Mockito.after(300).times(2)).probeRecap(any(), any());
    }

    @Test
    void differentKeyOffersSetupAndReturnsToTheQuestionEvenWithAnExistingProfile() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                "Original question", false, MODEL);
        callback(OWNER, "ai:otherkey:" + id);
        assertThat(lastMarkup().getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData())).contains("ai:add");
        beginSetup(OWNER);
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        selectAndProbe(OWNER);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), any(InlineKeyboardMarkup.class));
        assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:pickprofile:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Answer");
        callback(OWNER, lastButton("ai:resume:"));
        awaitAnalysisWorkers();
        verify(adapter).generateRecap(any(), eq(MODEL), eq("Original question"), eq(EXPORT));
    }

    @Test
    void anotherQuestionSurvivesReconnectingWhenNoProfileRemains() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var saved = vault.activeProfile(OWNER).orElseThrow().credential();
        String id = vault.rememberRecap(OWNER, register(EXPORT), saved, "Old question", false, MODEL);
        vault.delete(OWNER, saved.provider(), saved.revision());
        callback(OWNER, "ai:another:" + id);
        var markup = lastMarkup();
        assertThat(markup.getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getCallbackData())).contains("ai:add", "ai:another:" + id);
        beginSetup(OWNER);
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        selectAndProbe(OWNER);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), any(InlineKeyboardMarkup.class));
        assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:pickprofile:"));
        callback(OWNER, lastButton("ai:pickprofile:"));
        verify(messenger).askSensitiveReply(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("your question about the recap"));
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void replacementProbeFailureOffersRetryAndKeepsTheOldCredentialUntilSuccess() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER).orElseThrow();
        org.mockito.Mockito.doThrow(new AiProviders.Failure(AiProviders.Error.NETWORK)).doNothing()
                .when(adapter).probeRecap(any(), eq(MODEL));

        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));
        callback(OWNER, lastButton("ai:probe:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Could not complete the provider request"),
                any(InlineKeyboardMarkup.class));
        String retry = lastButton("ai:retryprobe:");
        assertThat(vault.activeProfile(OWNER)).contains(original);
        assertThat(vault.openKey(OWNER, original.credential())).isEqualTo(bytes(FAKE));

        callback(OWNER, retry);
        callback(OWNER, retry);
        verifySaved(OWNER);
        var saved = vault.activeProfile(OWNER).orElseThrow();
        assertThat(saved.credential().revision()).isNotEqualTo(original.credential().revision());
        assertThat(vault.openKey(OWNER, saved.credential())).isEqualTo(bytes(REPLACEMENT));
        verify(adapter, org.mockito.Mockito.times(2)).probeRecap(any(), eq(MODEL));
    }

    @Test
    void staleReplacementButtonCannotCollectAnotherSecretOrDiscardTheNewQuestion() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String old = replaceAction(OWNER, "openai");
        vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        callback(OWNER, old, 712);
        verify(messenger, org.mockito.Mockito.times(1)).askSensitiveReply(eq(OWNER), anyString());
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Answer");
        assertThat(flow.message(message(OWNER, "Current question"))).isTrue();
        awaitAnalysisWorkers();
        verify(adapter).generateRecap(any(), eq(MODEL), eq("Current question"), eq(EXPORT));
    }

    @Test
    void credentialChangeDuringSharedAdmissionStopsThePaidProbe() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(validationAdmission.acquireProbe(OWNER, "openai")).thenAnswer(call -> {
            vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
            return new AiValidationAdmission.Decision(AiValidationAdmission.Status.ADMITTED, () -> { });
        });
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, FAKE));
        awaitModels();
        selectAndProbe(OWNER);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter, never()).probeRecap(any(), any());
        assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst())).isEqualTo(bytes(REPLACEMENT));
    }

    @Test
    void authorizationRepromptRetainsOriginalReplacementRevision() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String originalRevision = vault.credentials(OWNER).getFirst().revision();
        org.mockito.Mockito.doThrow(new AiProviders.Failure(AiProviders.Error.AUTH))
                .doReturn(new AiProviders.CatalogResult(List.of(MODEL), AiProviders.CatalogState.AVAILABLE))
                .when(adapter).listTextCatalog(any(byte[].class));

        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider refused this key"), isNull());

        vault.saveProfile(OWNER, "openai", bytes("sk-proj-concurrent_new_key_5678"), MODEL);
        String concurrentRevision = vault.credentials(OWNER).getFirst().revision();
        assertThat(concurrentRevision).isNotEqualTo(originalRevision);
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        selectAndProbe(OWNER);

        assertThat(vault.credentials(OWNER).getFirst().revision()).isEqualTo(concurrentRevision);
        assertThat(vault.openKey(OWNER, vault.credentials(OWNER).getFirst()))
                .isEqualTo(bytes("sk-proj-concurrent_new_key_5678"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void deletingTheDefaultDoesNotSilentlySelectAnotherCredential() {
        var registry = (AiProviders) org.springframework.test.util.ReflectionTestUtils.getField(flow, "providers");
        when(registry.get("minimax")).thenReturn(adapter);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OWNER, "minimax", bytes(REPLACEMENT), MODEL);
        var profiles = vault.profiles(OWNER);
        var openai = profiles.stream().filter(p -> p.credential().provider().equals("openai"))
                .findFirst().orElseThrow();
        var minimax = profiles.stream().filter(p -> p.credential().provider().equals("minimax"))
                .findFirst().orElseThrow();
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential()).isEqualTo(openai.credential());

        callback(OWNER, "ai:remove:openai:" + openai.credential().revision());
        callback(OWNER, lastButton("ai:delete:"));

        assertThat(vault.activeProfile(OWNER)).isEmpty();
        assertThat(lastButton("ai:default:minimax:")).isEqualTo(
                "ai:default:minimax:" + minimax.credential().revision());
        callback(OWNER, lastButton("ai:default:minimax:"));
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential()).isEqualTo(minimax.credential());
    }

    @Test
    void cancellationStopsInFlightRecapAndKeepsExportDownloadable() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String data = EXPORT.repeat(1_200);
        String export = register(data);
        callback(OWNER, "ai:export:" + export);
        String confirm = lastButton("ai:summary:");
        assertThat(cancelFlow(flow, OWNER)).isTrue();
        callback(OWNER, confirm);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        callback(OWNER, "ai:export:" + export);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(adapter.generateRecap(any(), any(), eq("What happened?"), anyString())).thenAnswer(call -> {
            calls.incrementAndGet();
            started.countDown();
            assertThat(finish.await(2, TimeUnit.SECONDS)).isTrue();
            return "Never deliver this response [L1]";
        });
        callback(OWNER, legacyCustomAction());
        flow.message(message(OWNER, "What happened?"));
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT.repeat(1_200)));
        var providerStarted = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            providerStarted.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return "A response [L1]";
        });
        callback(OWNER, lastButton("ai:summary:"));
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
            verify(adapter).generateRecap(any(), any(), anyString(), anyString());
        } finally {
            releaseProvider.countDown();
            releaseUpdates.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void decidedCancelsWaitingBehindOtherOwnersDoNotBlockRunningAnalysisCancellation() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT.repeat(1_200)));
        var analyzing = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var heldUpdates = new CountDownLatch(256);
        var releaseUpdates = new CountDownLatch(1);
        var selected = new CountDownLatch(256);
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenAnswer(call -> {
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
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(analyzing.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(batch);
            assertThat(heldUpdates.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();

            bot.consume(List.of(pollingMessage(OWNER, "/cancel")));
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Stopped remaining analysis"), isNull());
            releaseProvider.countDown();
            awaitAnalysisWorkers();
            verify(adapter).generateRecap(any(), any(), anyString(), anyString());
        } finally {
            releaseProvider.countDown();
            releaseUpdates.countDown();
            bot.shutdownUpdates();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void pollingCancelsAnAcceptedConfirmationBeforeItCanRegisterAJob(boolean globalLimit) throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        String confirmation = lastButton("ai:summary:");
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
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Fresh answer [L1]");
        try {
            bot.consume(batch);
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            releaseOwner.countDown();
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            verify(adapter, org.mockito.Mockito.after(500).never()).generateRecap(any(), any(), anyString(), anyString());

            releaseOthers.countDown();
            bot.consume(List.of(pollingCallback(OWNER, "new export", "ai:export:" + export)));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                    .until(() -> !lastButton("ai:summary:").equals(confirmation));
            bot.consume(List.of(pollingCallback(OWNER, "custom", legacyCustomAction()),
                    pollingMessage(OWNER, "Focus on the new question")));
            verify(adapter, timeout(3000)).generateRecap(any(), any(), eq("Focus on the new question"), anyString());
        } finally {
            releaseOwner.countDown();
            releaseOthers.countDown();
            bot.shutdownUpdates();
        }
    }

    @Test
    void aNewConfirmationCanRunWhileAnAlreadyStartedCancelledRequestFinishes() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        String oldConfirm = lastButton("ai:summary:");
        var oldStarted = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        when(adapter.generateRecap(any(), any(), eq(AiAnalysis.briefInstruction("English")), anyString())).thenAnswer(call -> {
            oldStarted.countDown();
            assertThat(releaseOld.await(8, TimeUnit.SECONDS)).isTrue();
            return "Old answer [L1]";
        });
        when(adapter.generateRecap(any(), any(), eq("Fresh question"), anyString())).thenReturn("New answer [L1]");
        var bot = pollingBot(mock(BotSecurityGate.class), mock(ExportBotCommandHandler.class));
        try {
            bot.consume(List.of(pollingCallback(OWNER, "old confirmation", oldConfirm)));
            assertThat(oldStarted.await(5, TimeUnit.SECONDS)).isTrue();
            bot.consume(List.of(pollingMessage(OWNER, "/cancel"),
                    pollingCallback(OWNER, "open again", "ai:export:" + export)));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                    .until(() -> !lastButton("ai:summary:").equals(oldConfirm));
            bot.consume(List.of(pollingCallback(OWNER, "custom", legacyCustomAction()),
                    pollingMessage(OWNER, "Fresh question")));
            verify(adapter, timeout(2000)).generateRecap(any(), any(), eq("Fresh question"), anyString());
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("New answer"), any(InlineKeyboardMarkup.class));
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        var analyzing = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var notifying = new CountDownLatch(1);
        var releaseNotice = new CountDownLatch(1);
        var oldExportNotice = new CountDownLatch(1);
        var fillerStarted = new CountDownLatch(2);
        var fillersSubmitted = new CountDownLatch(18);
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenAnswer(call -> {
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
        var returningUsers = mock(BotUserUpserter.class);
        when(returningUsers.getLanguage(anyLong())).thenReturn(Optional.of("en"));
        var handler = new ExportBotCommandHandler(producer, messenger, mock(BotI18n.class), mock(BotKeyboards.class),
                sessions, returningUsers, mock(QueueDisplayBuilder.class));
        var bot = pollingBot(mock(BotSecurityGate.class), handler);
        try {
            if (saturated) {
                for (long owner = 1000; owner < 1018; owner++) {
                    bot.consume(List.of(pollingMessage(owner, "/cancel"), pollingCallback(owner, "after filler", "ai:large")));
                }
                assertThat(fillerStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(fillersSubmitted.await(5, TimeUnit.SECONDS)).isTrue();
            }
            callback(OWNER, lastButton("ai:summary:"));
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(REPLACEMENT), MODEL);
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
    void selectedModelRetryPreservesActiveRevisionAfterFailedProbe(AiProviders.Error failure) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER).orElseThrow();
        org.mockito.Mockito.doThrow(new AiProviders.Failure(failure)).doNothing()
                .when(adapter).probeRecap(any(), eq(MODEL));
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        assertThat(vault.activeProfile(OWNER)).contains(original);
        selectAndProbe(OWNER);
        verify(adapter, timeout(2000)).probeRecap(any(), eq(MODEL));
        assertThat(vault.activeProfile(OWNER)).contains(original);
        callback(OWNER, lastButton("ai:retryprobe:"));
        verifySaved(OWNER);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().revision())
                .isNotEqualTo(original.credential().revision());
        assertThat(vault.openKey(OWNER, vault.activeProfile(OWNER).orElseThrow().credential()))
                .isEqualTo(bytes(REPLACEMENT));
        verify(messenger, timeout(2000).times(1)).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void keyRevisionIsBoundToRecapPrompt() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        String old = lastButton("ai:summary:");
        vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
        callback(OWNER, old);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"),
                isNull());
    }

    @Test
    void pastSnapshotsExpireAndArePurged() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(FAKE), MODEL);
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
                org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), any());
        assertThat(vault.export(OWNER, id)).isEqualTo(bytes(EXPORT));
        callback(OWNER, action);
        verify(messenger).readExportDocument("fixture-document", bytes(EXPORT).length);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void repeatedOfferClicksShareTheDownloadWhileAnotherOfferCanProceed() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(FAKE), MODEL);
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
                org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), any(InlineKeyboardMarkup.class));
        verify(messenger, timeout(5000)).sendSensitive(eq(OTHER),
                org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), any(InlineKeyboardMarkup.class));
    }

    @Test
    void cancelInterruptsDownloadAndReopeningCannotStartAnotherUntilItExits() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(FAKE), MODEL);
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
                org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), any(InlineKeyboardMarkup.class));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> java.util.Arrays.equals(originalContent, new byte[originalContent.length]));
        assertThat(flow.isInteractive(OWNER)).isFalse();
        assertThatThrownBy(() -> vault.export(OWNER, action.substring("ai:offer:".length())))
                .isInstanceOf(AiVault.Unavailable.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "GOOGLE_API_KEY=AQ.syntheticFixtureOfAnotherProvider123456",
            "Authorization: Bearer sk-or-v1-synthetic_openrouter_key123456",
            "ANTHROPIC_API_KEY=\"sk-ant-synthetic_other_provider_key123456\""
    })
    void pastedKeyConfigurationNeverBecomesAPaidQuestionForAnotherProvider(String config) throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, config))).isTrue();
        awaitAnalysisWorkers();
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        assertThat(flow.message(message(OWNER, "What does GOOGLE_API_KEY mean?"))).isTrue();
        awaitAnalysisWorkers();
        verify(adapter).generateRecap(any(), eq(MODEL), eq("What does GOOGLE_API_KEY mean?"), eq(EXPORT));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "0123456789ab0123456789ab01234567.syntheticValue42",
            "sk-syntheticMoonshot1234567890"
    })
    void accidentallyPastedCredentialCannotBeConfirmedAsAnInstruction(String key) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));

        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, key))).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        assertThatThrownBy(() -> lastButton("ai:send:")).isInstanceOf(java.util.NoSuchElementException.class);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());

        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Answer");
        assertThat(flow.message(message(OWNER, "release_notes_december_2026"))).isTrue();
        verify(adapter, timeout(2000)).generateRecap(any(), any(), anyString(), eq(EXPORT));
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(FAKE), MODEL);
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
            beginSetup(OWNER);
            release.countDown();
            verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains(RECAP_PROMPT), any());
            assertThat(flow.message(message(OWNER, REPLACEMENT))).isTrue();
            awaitModels();
            selectAndProbe(OWNER);
            verifySaved(OWNER);
        } finally {
            release.countDown();
        }
    }

    @Test
    void disabledVaultAndInvalidOfferMetadataFailClosed() {
        var large = new AiExportController.OfferRequest(OWNER, 10, AiVault.MAX_BYTES + 1L);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        assertThat(controller.offer(large).getStatusCode().value()).isEqualTo(404);
        var disabled = new AiVault(jdbc, "invalid base64", "");
        var otherController = new AiExportController(disabled, mock(BotI18n.class), mock(BotUserUpserter.class));
        assertThat(otherController.offer(large).getStatusCode().value()).isEqualTo(404);
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 10, 0))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.offer(new AiExportController.OfferRequest(-1, 10, 100))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, -1, 100))
                .getStatusCode().value()).isEqualTo(400);
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenThrow(new IllegalStateException("synthetic DB failure"));
        var failing = new AiExportController(vault, mock(BotI18n.class), users);
        assertThat(failing.offer(new AiExportController.OfferRequest(OWNER, 10, 100))
                .getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void setupEnablesCustomQuestionFromExport() {
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("Add an API key"), any(InlineKeyboardMarkup.class));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        selectAndProbe(OWNER);
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), any(InlineKeyboardMarkup.class));
        assertThat(lastButton("ai:export:")).isEqualTo("ai:export:" + export);
        callback(OWNER, lastButton("ai:export:"));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Extract the key decisions."), eq(EXPORT)))
                .thenReturn("Decision");
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Extract the key decisions."))).isTrue();
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Decision"), any(InlineKeyboardMarkup.class));
    }

    @Test
    void cancellationDuringKeyVerificationDiscardsTheCandidate() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(adapter.listTextModels(any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return List.of(MODEL);
        });
        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(cancelFlow(flow, OWNER)).isTrue();
        release.countDown();
        verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), isNull());
        assertThat(vault.credentials(OWNER)).isEmpty();
    }

    @Test
    void selectingProviderUsesOnlyItsCredentialAndShowsSafeProviderError() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OWNER, "minimax", bytes(REPLACEMENT), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenAnswer(call -> {
            assertThat((byte[]) call.getArgument(0)).isEqualTo(bytes(FAKE));
            throw new AiProviders.Failure(AiProviders.Error.AUTH);
        });
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The key or model"), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER)).isEmpty();
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 10, 100))
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void rejectsForgedButtonsAndKeysOutsideSettingsWithoutChangingState() {
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        verify(adapter, never()).listTextModels(any());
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
    void keyIntakeUsesOneReplyAndDeletesThePromptAndKeyMessage() {
        beginSetup(OWNER);
        assertThat(flow.isInteractive(OWNER)).isTrue();
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        verify(messenger).deleteSensitiveMessage(OWNER, 99);
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger, org.mockito.Mockito.times(3)).deleteSensitiveMessage(eq(OWNER), anyInt());
    }

    @Test
    void zaiCanBeConfiguredAndRecapsTheSelectedExport() {
        var glm = new AiProviders.Model("glm-4.7-flash", 28_000,
                java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        String glmKey = "fixture".repeat(4) + ".sample00";
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("zai")).thenReturn(adapter);
        when(registry.recapModel(any())).thenReturn(glm);
        when(adapter.id()).thenReturn("zai");
        when(adapter.label()).thenReturn("Z.ai / GLM");
        when(adapter.listTextModels(any())).thenReturn(List.of(glm));
        when(adapter.generateRecap(any(), eq(glm), anyString(), eq(EXPORT))).thenReturn("GLM recap fixture");
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(anyLong())).thenReturn(Optional.of("en"));
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger, new BotI18n(new BotI18nConfig().botMessageSource()), users);

        beginSetup(OWNER);
        flow.message(message(OWNER, glmKey));
        awaitModels();
        assertThat(vault.activeProfile(OWNER)).isEmpty();
        selectAndProbe(OWNER);
        verifySaved(OWNER);
        var profile = vault.activeProfile(OWNER).orElseThrow();
        assertThat(profile.credential().provider()).isEqualTo("zai");
        assertThat(profile.modelId()).isEqualTo("glm-4.7-flash");
        assertThat(vault.openKey(OWNER, profile.credential())).isEqualTo(bytes(glmKey));
        assertThat(jdbc.queryForObject("SELECT secret FROM ai_credentials", byte[].class)).isNotEqualTo(bytes(glmKey));

        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("GLM recap fixture"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), eq(glm), anyString(), eq(EXPORT));
    }

    @Test
    void unsupportedProvidersCannotStartSetup() {
        callback(OWNER, "ai:custom:c-fixture");
        callback(OWNER, "ai:replace:moonshot");
        flow.message(message(OWNER, FAKE));
        verify(adapter, never()).listTextModels(any());
        assertThat(vault.activeProfile(OWNER)).isEmpty();
    }

    @Test
    void expiredSetupNeverSavesATokenAndSchedulerClearsExpiredState() {
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("openai")).thenReturn(adapter);
        when(registry.recapModel(any())).thenAnswer(call -> fixtureModel(call.getArgument(0)));
        var time = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), time::get);
        beginSetup(OWNER);
        time.updateAndGet(t -> t.plusSeconds(601));
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(adapter, never()).listTextModels(any());
        assertThat(flow.isInteractive(OWNER)).isFalse();

        beginSetup(OWNER);
        time.updateAndGet(t -> t.plusSeconds(601));
        Message link = message(OWNER, "https://t.me/fixture");
        when(link.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(link)).isFalse();
        beginSetup(OWNER);
        beginSetup(OTHER);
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
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        String oldSummary = lastButton("ai:summary:");
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, oldSummary);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, " "))).isTrue();
        assertThat(flow.message(message(OWNER, "x".repeat(2001)))).isTrue();
        assertThat(flow.message(message(OWNER, "/unknown"))).isFalse();
        assertThat(flow.message(message(OWNER, "/settings"))).isFalse();
        callback(OWNER, replaceAction(OWNER, "openai"));
        assertThat(flow.message(message(OWNER, "sk-ant-synthetic_not_a_real_key1234"))).isTrue();
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, oldSummary);
        verify(adapter, never()).listTextModels(any());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());

        assertThat(flow.message(message(0, FAKE))).isFalse();
        Message foreign = message(OWNER, FAKE);
        when(foreign.getChatId()).thenReturn(OTHER);
        assertThat(flow.message(foreign)).isFalse();
        assertThat(flow.message(mock(Message.class))).isFalse();
    }

    @Test
    void splitsLongAnswersAndRejectsDuplicateActiveJobs() throws Exception {
        var priced = new AiProviders.Model("fixture", 28_000, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE);
        when(adapter.models()).thenReturn(List.of(priced));
        var inflight = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String longAnswer = "x".repeat(3499) + "🌿 complete [L1]";
        when(adapter.generateRecap(any(), eq(priced), anyString(), anyString())).thenAnswer(call -> {
            inflight.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return longAnswer;
        });
        vault.saveProfile(OWNER, "openai", bytes(FAKE), priced);
        String export = register(EXPORT);
        try {
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, legacyCustomAction());
            assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
            assertThat(inflight.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(flow.canCancel(OWNER)).isTrue();
            callback(OWNER, "ai:export:" + export);
            callback(OWNER, lastButton("ai:summary:"));
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    isNull());
        } finally {
            release.countDown();
        }
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("🌿 complete"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void cancellingDuringTheFirstAnswerMessageStopsTheRemainingMessages() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var firstPart = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        when(adapter.generateRecap(any(), any(), anyString(), anyString()))
                .thenReturn("a".repeat(3500) + "second piece [L1]");
        org.mockito.Mockito.doAnswer(call -> {
            firstPart.countDown();
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
            delivered.countDown();
            return true;
        }).when(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("aaaa"), isNull());
        var bot = pollingBot(mock(BotSecurityGate.class), mock(ExportBotCommandHandler.class));
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, legacyCustomAction());
            assertThat(flow.message(message(OWNER, "List all customers"))).isTrue();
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
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenAnswer(invocation -> {
            int count = calls.incrementAndGet();
            if (count <= 2) {
                firstTwoStarted.countDown();
                // The test releases both workers in finally, even if filling the queue fails.
                release.await();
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
                vault.saveProfile(user, "openai", bytes(FAKE), MODEL);
                String export = vault.register(user, bytes(EXPORT));
                callback(user, "ai:export:" + export);
                callback(user, lastButton("ai:summary:"));
            }
            assertThat(firstTwoStarted.await(2, TimeUnit.SECONDS)).isTrue();
            vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
            callback(OWNER, "ai:export:" + register("20261208 Retry fixture"));
            String confirmation = lastButton("ai:summary:");
            callback(OWNER, confirmation);
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    isNull());

            assertThat(cancelFlow(flow, 109)).isTrue();
            callback(OWNER, confirmation);
            verify(messenger).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("🕐 In the queue"), any(InlineKeyboardMarkup.class));
            release.countDown();
            assertThat(queueMadeSpace.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, confirmation);
            // A free slot says nothing about completion of the retry at the back of the queue.
            awaitAnalysisWorkers();
            verify(messenger).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("Fixture answer"), any(InlineKeyboardMarkup.class));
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
        when(registry.recapModel(any())).thenAnswer(call -> fixtureModel(call.getArgument(0)));
        when(registry.adapters()).thenReturn(List.of(adapter));
        var model = new AiProviders.Model("small-fixture", 28_000, null, null);
        when(adapter.models()).thenReturn(List.of(model));
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), clock::get);

        var blocked = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(adapter.generateRecap(any(), eq(model), anyString(), anyString())).thenAnswer(call -> {
            blocked.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return "Fixture answer [L1]";
        });
        try {
            for (long owner : new long[]{OWNER, OTHER, 81L}) {
                vault.saveProfile(owner, "openai", bytes(FAKE), model);
                String export = vault.register(owner, bytes(EXPORT.repeat(800)));
                callback(owner, "ai:export:" + export);
                callback(owner, lastButton("ai:summary:"));
            }
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            beginSetup(82L);
            flow.message(message(82L, FAKE));
            awaitModels();
            selectAndProbe(82L);
            verify(messenger, timeout(2000)).sendSensitive(eq(82L),
                    org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), isNull());

            clock.updateAndGet(time -> time.plusSeconds(121));
            release.countDown();
            verify(messenger, timeout(2000).times(3)).sendSensitive(anyLong(),
                    org.mockito.ArgumentMatchers.contains("two-minute analysis limit"), any(InlineKeyboardMarkup.class));
            verify(adapter, org.mockito.Mockito.times(2)).generateRecap(any(), eq(model), anyString(), anyString());
        } finally {
            release.countDown();
        }
    }

    @Test
    void limitsQueuedWorkAndCancelsCandidatesWithoutLeakingOrSendingThem() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(adapter.listTextModels(any())).thenAnswer(call -> {
            started.countDown();
            release.await(3, TimeUnit.SECONDS);
            return List.of(MODEL);
        });
        try {
            for (long user = 100; user < 110; user++) {
                beginSetup(user);
                assertThat(flow.message(message(user, FAKE))).isTrue();
            }
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            beginSetup(OTHER);
            flow.message(message(OTHER, FAKE));
            verify(messenger).sendSensitive(eq(OTHER), org.mockito.ArgumentMatchers.contains("queue is busy"),
                    any(InlineKeyboardMarkup.class));
            String retry = lastButton("ai:retrymodels:");
            for (long user = 100; user < 110; user++) {
                assertThat(cancelFlow(flow, user)).isTrue();
            }
            release.countDown();
            var checks = (java.util.concurrent.ThreadPoolExecutor)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "keyChecks");
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2))
                    .until(() -> checks.getActiveCount() == 0 && checks.getQueue().isEmpty());
            callback(OTHER, retry);
            awaitModels();
            assertThat(lastButton("ai:model:")).startsWith("ai:model:");
        } finally {
            release.countDown();
        }
        verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(anyLong(),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), isNull());
        verify(adapter, org.mockito.Mockito.atLeast(2)).listTextModels(any());
        assertThat(vault.credentials(OTHER)).isEmpty();
    }

    @Test
    void rejectsExpiredConsentAndAllowsDeletingAKeyForADisabledConnection() {
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("openai")).thenReturn(adapter);
        when(registry.recapModel(any())).thenAnswer(call -> fixtureModel(call.getArgument(0)));
        var time = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), time::get);
        vault.save(OWNER, "c-previous", bytes(REPLACEMENT), false);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:keys");
        var old = vault.credentials(OWNER).stream().filter(c -> c.provider().equals("c-previous"))
                .findFirst().orElseThrow();
        callback(OWNER, "ai:remove:c-previous:" + old.revision());
        callback(OWNER, lastButton("ai:delete:"));
        assertThat(vault.credentials(OWNER)).extracting(AiVault.Credential::provider).containsExactly("openai");
        callback(OWNER, "ai:export:" + register(EXPORT));
        time.updateAndGet(t -> t.plusSeconds(601));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"),
                isNull());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void replyingWithAnInstructionContainingALinkContinuesTheAnalysis() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Answer");
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Compare this with https://t.me/fixture please"))).isTrue();
        verify(adapter, timeout(2000)).generateRecap(any(), any(), eq("Compare this with https://t.me/fixture please"), eq(EXPORT));
    }

    @Test
    void slowTelegramReplyDoesNotPreventAnotherOwnerFromCancelling() throws Exception {
        beginSetup(OTHER);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return 99;
        });
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> beginSetup(OWNER));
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
        flow.retryReceipts();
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
                .isEqualTo(expected ? 1 : 0);
        var endpoint = new AiExportController(configured, i18n, users);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("en"));
        if (expected) {
            configured.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        }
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
    void eligibleOffersUseBotLanguageAndOversizeHasNoButton() {
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("de"));
        var endpoint = new AiExportController(vault, new BotI18n(new BotI18nConfig().botMessageSource()), users);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var standard = endpoint.offer(new AiExportController.OfferRequest(OWNER, 10, 2_048)).getBody();
        var large = endpoint.offer(new AiExportController.OfferRequest(OWNER, 11, AiVault.MAX_BYTES + 1L)).getStatusCode().value();

        assertThat(standard).containsEntry("label", "📝 Zusammenfassung");
        assertThat(standard.get("callback")).startsWith("ai:offer:");
        assertThat(large).isEqualTo(404);
    }

    private void awaitAnalysisWorkers() throws InterruptedException {
        awaitWorkers("requests");
        awaitWorkers("managedRequests");
    }

    private void awaitWorkers(String pool) throws InterruptedException {
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, pool);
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
            requests.prestartAllCoreThreads();
            assertThat(requests.getQueue().offer(barrier, 5, TimeUnit.SECONDS)).isTrue();
            assertThat(requests.getQueue().offer(barrier, 5, TimeUnit.SECONDS)).isTrue();
            assertThat(idle.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
        // Releasing the barriers does not make the executors idle synchronously.
        // The next pump uses the pool's actual capacity to decide admission.
        org.awaitility.Awaitility.await().pollDelay(java.time.Duration.ZERO)
                .pollInterval(java.time.Duration.ofMillis(2)).atMost(5, TimeUnit.SECONDS)
                .until(() -> requests.getActiveCount() == 0 && requests.getQueue().isEmpty());
    }

    private static boolean cancelFlow(BotAiFlow flow, long owner) {
        var analysis = flow.stopAnalysis(owner);
        flow.invalidateCurrentFlow(owner);
        boolean cleared = flow.clearCancelledFlow(owner);
        flow.notifyCancellation(owner, analysis, cleared);
        return analysis != null || cleared;
    }

    @Test
    void savedLegacyKeyCanBeConfiguredWithoutBeingEnteredAgain() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        var legacy = vault.credentials(OWNER).getFirst();
        assertThat(controller.offer(new AiExportController.OfferRequest(OWNER, 10, 100))
                .getStatusCode().value()).isEqualTo(200);
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:configure:"));
        awaitModels();
        selectAndProbe(OWNER);
        verifySaved(OWNER);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().revision()).isNotEqualTo(legacy.revision());
        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void deniedSharedAdmissionPreventsTheProviderCatalogRequest() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(validationAdmission.acquire(OWNER, "openai")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.WAIT, null));

        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:configure:"));

        verify(validationAdmission, timeout(2000)).acquire(OWNER, "openai");
        verify(adapter, never()).listTextModels(any(byte[].class));
    }

    @Test
    void forbiddenCatalogEndsSetupWithoutSavingTheCandidate() {
        when(adapter.listTextCatalog(any(byte[].class))).thenReturn(new AiProviders.CatalogResult(
                List.of(), AiProviders.CatalogState.FORBIDDEN));

        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();

        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider does not allow this account to list models"), isNull());
        verify(adapter, never()).probeRecap(any(), any());
        assertThat(vault.credentials(OWNER)).isEmpty();
        assertThat(flow.isInteractive(OWNER)).isFalse();
    }

    @Test
    void durableRetryUsesTheModelSavedWithTheFailedRecap() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var savedModel = new AiProviders.Model("recovery-fixture", 24_000, null, null);
        String recovery = vault.rememberRecap(OWNER, register(EXPORT),
                vault.activeProfile(OWNER).orElseThrow().credential(), "Saved recovery question", true, savedModel);
        when(adapter.generateRecap(any(), eq(savedModel), eq("Saved recovery question"), eq(EXPORT)))
                .thenReturn("Recovered with saved model");

        callback(OWNER, "ai:retry:" + recovery);

        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Recovered with saved model"), any(InlineKeyboardMarkup.class));
        verify(adapter).generateRecap(any(), eq(savedModel), eq("Saved recovery question"), eq(EXPORT));
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo(MODEL.id());
    }

    @Test
    void deniedSharedAdmissionPreventsTheProviderProbeAndProfileSave() {
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        when(validationAdmission.acquireProbe(OWNER, "openai")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.SATURATED, null));

        selectAndProbe(OWNER);

        verify(validationAdmission).acquire(OWNER, "openai");
        verify(validationAdmission, timeout(2000)).acquireProbe(OWNER, "openai");
        verify(adapter, never()).probeRecap(any(), any());
        assertThat(vault.activeProfile(OWNER)).isEmpty();
        assertThat(flow.isInteractive(OWNER)).isTrue();
    }

    @Test
    void modelButtonsPageAndProbeOnlyTheSelectedModel() {
        var models = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new AiProviders.Model("gpt-fixture-" + i, 28_000, null, null)).toList();
        when(adapter.listTextModels(any())).thenReturn(models);
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        String secondPage = lastButton("ai:page:");
        assertThat(secondPage).endsWith(":1");
        String pagePrefix = secondPage.substring(0, secondPage.lastIndexOf(':') + 1);
        callback(OWNER, pagePrefix + "-1");
        callback(OWNER, pagePrefix + "2");
        callback(OWNER, secondPage);
        assertThat(lastButton("ai:model:")).endsWith(":9");
        callback(OWNER, pagePrefix + "0");
        assertThat(lastButton("ai:model:")).endsWith(":7");
        callback(OWNER, secondPage);
        callback(OWNER, lastButton("ai:model:"));
        String oldProbe = lastButton("ai:probe:");
        callback(OWNER, lastButton("ai:backmodels:"));
        assertThat(lastButton("ai:model:")).endsWith(":9");
        callback(OWNER, lastButton("ai:model:"));
        callback(OWNER, oldProbe);
        verify(adapter, never()).probeRecap(any(), any());
        callback(OWNER, lastButton("ai:probe:"));
        verifySaved(OWNER);
        verify(adapter).probeRecap(any(), eq(models.getLast()));
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo("gpt-fixture-9");
    }

    @Test
    void attachmentReplyDoesNotSubmitAndStartClearsTheRecapPrompt() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, null))).isTrue();
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("Send a request"), isNull());
        assertThat(flow.message(message(OWNER, "/start"))).isFalse();
        assertThat(flow.isInteractive(OWNER)).isFalse();
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void queuedRecapDoesNotUseAnOldProfileAfterReplacement() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var requests = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var blocked = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        Runnable hold = () -> {
            blocked.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            requests.execute(hold);
            requests.execute(hold);
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            vault.saveProfile(OWNER, "openai", bytes(REPLACEMENT), MODEL);
        } finally {
            release.countDown();
        }
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void savedProbePriceIsShownAndProviderCannotEchoKeyToChat() {
        var priced = new AiProviders.Model("gpt-priced", 28_000, java.math.BigDecimal.ONE, java.math.BigDecimal.TEN);
        when(adapter.listTextModels(any())).thenReturn(List.of(priced));
        when(adapter.models()).thenReturn(List.of(priced));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("input USD 1, output USD 10"), any(InlineKeyboardMarkup.class));
        callback(OWNER, lastButton("ai:probe:"));
        verifySaved(OWNER);
        when(adapter.generateRecap(any(), eq(priced), anyString(), eq(EXPORT))).thenReturn("echo " + FAKE);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("The provider returned"), isNull());
        verify(messenger, never()).sendSensitive(anyLong(), org.mockito.ArgumentMatchers.contains(FAKE), any());
    }

    @Test
    void noModelsLeavesPreviouslyVerifiedProfileUntouched() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER);
        when(adapter.listTextModels(any())).thenReturn(List.of());
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        verify(messenger, timeout(2000)).sendSensitive(OWNER,
                "No compatible text models were returned for this key.", null);
        assertThat(vault.activeProfile(OWNER)).isEqualTo(original);
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void existingExportCanOfferSetupAfterProfileIsRemoved() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var key = vault.activeProfile(OWNER).orElseThrow().credential();
        vault.delete(OWNER, key.provider(), key.revision());
        callback(OWNER, "ai:export:" + register(EXPORT));
        assertThat(lastButton("ai:add")).isEqualTo("ai:add");
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void oldOrCrossProviderCredentialCannotBeConfigured() {
        vault.save(OWNER, "openai", bytes(FAKE), true);
        String revision = vault.credentials(OWNER).getFirst().revision();
        callback(OWNER, "ai:configure:zai:" + revision);
        callback(OWNER, "ai:configure:minimax:" + revision);
        callback(OWNER, "ai:configure:openai:" + java.util.UUID.randomUUID());
        verify(adapter, never()).listTextModels(any());
        assertThat(vault.activeProfile(OWNER)).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class, names = {"MODEL", "CONTEXT", "QUOTA"})
    void generationFailurePreservesCredentialsAndOffersRecovery(AiProviders.Error failure) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.generateRecap(any(), any(), anyString(), anyString()))
                .thenThrow(new AiProviders.Failure(failure));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        String message = switch (failure) {
            case MODEL -> "The API route or model";
            case CONTEXT -> "This export does not fit";
            default -> "The provider reported a limit";
        };
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith(message), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER)).isPresent();
    }

    @Test
    void defaultRecapUsesLanguageFromBotSettings() {
        var registry = mock(AiProviders.class);
        when(registry.get("openai")).thenReturn(adapter);
        when(registry.recapModel(any())).thenReturn(MODEL);
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("ru"));
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger, new BotI18n(new BotI18nConfig().botMessageSource()), users);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String brief = "Я".repeat(629) + ".";
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn(brief + " Лишняя фраза.");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(adapter, timeout(2000)).generateRecap(any(), eq(MODEL),
                eq(AiAnalysis.briefInstruction("Russian")), eq(EXPORT));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq(brief), any(InlineKeyboardMarkup.class));
    }

    private AiProviders.Model fixtureModel(AiVault.Profile profile) {
        return adapter.models().stream().filter(m -> m.id().equals(profile.modelId())).findFirst().orElse(MODEL);
    }

    private void beginSetup(long owner) {
        callback(owner, "ai:add");
        callback(owner, lastButton("ai:issuer:"));
    }

    private void awaitModels() {
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3))
                .ignoreException(java.util.NoSuchElementException.class).untilAsserted(
                        () -> assertThat(lastButton("ai:model:")).startsWith("ai:model:"));
    }

    private void selectAndProbe(long owner) {
        callback(owner, lastButton("ai:model:"));
        callback(owner, lastButton("ai:probe:"));
    }

    private void verifySaved(long owner) {
        verify(messenger, timeout(2000)).sendSensitive(eq(owner),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), isNull());
    }

    private void openFailedRecapChoice() {
        String recovery = vault.rememberRecap(OWNER, register(EXPORT), vault.credentials(OWNER).getFirst(),
                AiAnalysis.briefInstruction("English"), true, MODEL);
        callback(OWNER, "ai:otherkey:" + recovery);
        callback(OWNER, lastButton("ai:profileback:"));
    }

    private String register(String content) {
        return vault.register(OWNER, bytes(content));
    }

    private void callback(long owner, String data) {
        var msg = message(owner, null);
        callback(msg, data);
    }

    private void callback(long owner, String data, int messageId) {
        var msg = message(owner, "Existing bot screen");
        when(msg.getMessageId()).thenReturn(messageId);
        callback(msg, data);
    }

    private void callback(Message msg, String data) {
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

    private String replaceAction(long owner, String provider) {
        String revision = vault.credentials(owner).stream()
                .filter(key -> key.provider().equals(provider))
                .map(AiVault.Credential::revision).findFirst().orElseThrow();
        return "ai:replace:" + provider + ":" + revision;
    }

    private InlineKeyboardMarkup lastMarkup() {
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("sendSensitive"))
                .map(call -> (InlineKeyboardMarkup) call.getArgument(2))
                .filter(java.util.Objects::nonNull).reduce((a, b) -> b).orElseThrow();
    }

    // Already delivered Telegram keyboards remain clickable after the upgrade.
    private String legacyCustomAction() {
        return lastButton("ai:summary:").replace("ai:summary:", "ai:custom:");
    }

    private String lastButton(String prefix) {
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("sendSensitive"))
                .map(call -> (InlineKeyboardMarkup) call.getArgument(2))
                .filter(java.util.Objects::nonNull)
                .flatMap(markup -> markup.getKeyboard().stream().flatMap(List::stream))
                .map(button -> button.getCallbackData()).filter(data -> data != null && data.startsWith(prefix))
                .reduce((a, b) -> b).orElseThrow();
    }

    private String lastEditedButton(int screenId, String prefix) {
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("tryEditMessageWithOutcome"))
                .filter(call -> call.getArgument(1, Integer.class) == screenId)
                .map(call -> (InlineKeyboardMarkup) call.getArgument(3))
                .flatMap(markup -> markup.getKeyboard().stream().flatMap(List::stream))
                .map(button -> button.getCallbackData()).filter(data -> data != null && data.startsWith(prefix))
                .reduce((a, b) -> b).orElseThrow();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void oldOrUnavailableReplyPromptDoesNotAcceptAKeyOrAnInstruction() {
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(0, 99);
        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(adapter, never()).listTextModels(any());
        beginSetup(OWNER);
        var wrongReply = message(OWNER, FAKE);
        when(wrongReply.getReplyToMessage().getMessageId()).thenReturn(98);
        assertThat(flow.message(wrongReply)).isTrue();
        verify(adapter, never()).listTextModels(any());
        assertThat(flow.message(message(OWNER, "ordinary unrelated content"))).isTrue();
        verify(adapter, never()).listTextModels(any());

        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, legacyCustomAction());
        var unrelatedInstruction = message(OWNER, "ordinary message");
        when(unrelatedInstruction.getReplyToMessage()).thenReturn(null);
        assertThat(flow.message(unrelatedInstruction)).isFalse();
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void cancellationDuringAnExplicitProviderProbePreservesTheExistingKey() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var original = vault.activeProfile(OWNER).orElseThrow();
        var inProbe = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            inProbe.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(adapter).probeRecap(any(), eq(MODEL));
        callback(OWNER, replaceAction(OWNER, "openai"));
        flow.message(message(OWNER, REPLACEMENT));
        awaitModels();
        selectAndProbe(OWNER);
        try {
            assertThat(inProbe.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(cancelFlow(flow, OWNER)).isTrue();
            release.countDown();
            verify(messenger, org.mockito.Mockito.after(300).never()).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), isNull());
            assertThat(vault.activeProfile(OWNER)).contains(original);
        } finally {
            release.countDown();
        }
    }
    @Test
    void incompleteOrOverQuotaDocumentCannotCreateAnAnalysisConsent() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OTHER, "openai", bytes(FAKE), MODEL);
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
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void callbackAndMessageGuardsRejectForeignUpdatesAndMalformedActions() {
        assertThat(BotAiFlow.isAiCallback(null)).isFalse();
        assertThat(BotAiFlow.isAiCallback("sub:confirm")).isFalse();
        assertThat(BotAiFlow.isAiCallback("ai:keys")).isTrue();
        assertThat(flow.canCancel(OWNER)).isFalse();

        var plain = mock(CallbackQuery.class);
        when(plain.getData()).thenReturn("sub:confirm");
        assertThat(flow.callback(plain, message(OWNER, null))).isFalse();
        verify(messenger, never()).answerCallback(anyString());

        var zeroOwner = mock(CallbackQuery.class);
        when(zeroOwner.getData()).thenReturn("ai:keys");
        when(zeroOwner.getId()).thenReturn("zero");
        var zeroUser = mock(User.class);
        when(zeroUser.getId()).thenReturn(0L);
        when(zeroOwner.getFrom()).thenReturn(zeroUser);
        assertThat(flow.callback(zeroOwner, message(OWNER, null))).isTrue();
        verify(messenger).answerCallback("zero");
        verify(messenger, never()).sendSensitive(eq(0L), anyString(), any());

        var foreign = mock(CallbackQuery.class);
        when(foreign.getData()).thenReturn("ai:keys");
        when(foreign.getId()).thenReturn("foreign");
        User foreignUser = mock(User.class);
        when(foreignUser.getId()).thenReturn(OWNER);
        when(foreign.getFrom()).thenReturn(foreignUser);
        assertThat(flow.callback(foreign, message(OTHER, null))).isTrue();
        verify(messenger).answerCallback("foreign");
        verify(messenger, never()).sendSensitive(eq(OWNER), anyString(), any());

        var malformed = mock(CallbackQuery.class);
        when(malformed.getData()).thenReturn("ai:remove");
        when(malformed.getId()).thenReturn("malformed");
        when(malformed.getFrom()).thenReturn(foreignUser);
        assertThat(flow.callback(malformed, message(OWNER, null))).isTrue();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("AI analysis"), isNull());

        assertThat(flow.message(mock(Message.class))).isFalse();
        Message foreignMessage = message(OWNER, "ordinary text");
        when(foreignMessage.getChatId()).thenReturn(OTHER);
        assertThat(flow.message(foreignMessage)).isFalse();
    }

    @Test
    void expiredKeyReplyIsDeletedAndClearsTheInteractiveFlow() {
        var time = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());
        var registry = mock(AiProviders.class);
        when(registry.adapters()).thenReturn(List.of(adapter));
        when(registry.get("openai")).thenReturn(adapter);
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), mock(BotUserUpserter.class), time::get);
        beginSetup(OWNER);
        assertThat(flow.canCancel(OWNER)).isTrue();

        time.updateAndGet(t -> t.plusSeconds(601));
        Message reply = message(OWNER, FAKE);
        assertThat(flow.message(reply)).isTrue();
        verify(messenger).deleteSensitiveMessage(OWNER, 10);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(adapter, never()).listTextModels(any());
        assertThat(flow.isInteractive(OWNER)).isFalse();
        assertThat(flow.canCancel(OWNER)).isFalse();
    }

    @Test
    void incompleteProviderRatesUseTheUnknownPriceLabel() {
        var incompletePrice = new AiProviders.Model("fixture-partial-price", 28_000,
                java.math.BigDecimal.ONE, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(incompletePrice));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();
        callback(OWNER, lastButton("ai:model:"));

        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("Unknown"),
                any(InlineKeyboardMarkup.class));
        assertThat(lastButton("ai:probe:")).startsWith("ai:probe:");
    }

    @Test
    void keyNavigationKeepsOneScreenAndOnlySendsTheProtectedInputPrompt() {
        callback(OWNER, "ai:keys", 712);
        callback(OWNER, "ai:add", 712);
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.startsWith("Which service issued"), keyboard.capture());
        String issuer = keyboard.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        callback(OWNER, issuer, 712);
        verify(messenger).askSensitiveReply(eq(OWNER), anyString());
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();
        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(712), eq("Choose a model"), keyboard.capture());
        String model = keyboard.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        callback(OWNER, model, 712);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.contains("fixture"), keyboard.capture());
        String probe = keyboard.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        callback(OWNER, probe, 712);
        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.startsWith("✅ Key saved."), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo(MODEL.id());
        verify(messenger, never()).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void backFromProviderSelectionRestoresKeysWithoutStartingAnExportOrAskingForAKey() {
        callback(OWNER, "ai:add", 712);
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.startsWith("Which service issued"), keyboard.capture());
        String back = keyboard.getValue().getKeyboard().getLast().getFirst().getCallbackData();
        callback(OWNER, back, 712);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.contains("Manage API keys"), any(InlineKeyboardMarkup.class));
        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
        verify(messenger, never()).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void backFromKeyPromptReturnsToKeysWithoutReportingAnalysisCancellation() {
        callback(OWNER, "ai:add", 712);
        callback(OWNER, lastEditedButton(712, "ai:issuer:"), 712);
        callback(OWNER, lastEditedButton(712, "ai:cancelkey:"), 712);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                eq("🔑 Manage API keys"), any(InlineKeyboardMarkup.class));
        verify(adapter, never()).listTextCatalog(any());
    }

    @Test
    void callbacksFromAnotherScreenCannotTakeOverAKeyFlow() {
        callback(OWNER, "ai:add", 712);
        String issuer = lastEditedButton(712, "ai:issuer:");
        callback(OWNER, issuer, 713);
        callback(OWNER, lastEditedButton(712, "ai:cancelkey:"), 713);
        verify(messenger, never()).tryEditMessageWithOutcome(eq(OWNER), eq(713), anyString(), any());
        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
        callback(OWNER, "ai:keys", 712);
        callback(OWNER, issuer, 712);
        verify(messenger, never()).askSensitiveReply(eq(OWNER), anyString());
    }

    @Test
    void invalidKeyKeepsTheSameScreenAndIssuesAnotherProtectedPrompt() {
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(99, 100);
        callback(OWNER, "ai:add", 712);
        callback(OWNER, lastEditedButton(712, "ai:issuer:"), 712);
        assertThat(flow.message(message(OWNER, "not a key"))).isTrue();
        verify(messenger, org.mockito.Mockito.times(2)).askSensitiveReply(eq(OWNER), anyString());
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.startsWith("That does not look like the selected API key"), any());
        verify(messenger, never()).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void changingTheDefaultAndRemovingACredentialBothRefreshTheSameKeyList() {
        var registry = (AiProviders) org.springframework.test.util.ReflectionTestUtils.getField(flow, "providers");
        when(registry.get("minimax")).thenReturn(adapter);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.saveProfile(OWNER, "minimax", bytes(REPLACEMENT), MODEL);
        callback(OWNER, "ai:keys", 712);
        callback(OWNER, lastEditedButton(712, "ai:default:minimax:"), 712);
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().provider()).isEqualTo("minimax");
        callback(OWNER, lastEditedButton(712, "ai:remove:openai:"), 712);
        callback(OWNER, lastEditedButton(712, "ai:delete:"), 712);
        assertThat(vault.credentials(OWNER)).extracting(AiVault.Credential::provider).containsExactly("minimax");
        verify(messenger, never()).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void recapNavigationAndBackButtonsReuseTheTextScreen() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        openFailedRecapChoice();
        callback(OWNER, lastButton("ai:pickrecap:"), 722);
        callback(OWNER, lastEditedButton(722, "ai:profileback:"), 722);
        callback(OWNER, lastEditedButton(722, "ai:oncemodels:"), 722);
        var markup = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(722), eq("Choose a model"), markup.capture());
        callback(OWNER, lastEditedButton(722, "ai:recapback:"), 722);
        assertThat(lastEditedButton(722, "ai:oncemodels:")).startsWith("ai:oncemodels:");
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void failedModelLookupReturnsToRecapOnTheSameScreen() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        when(adapter.listTextCatalog(any())).thenReturn(new AiProviders.CatalogResult(List.of(),
                AiProviders.CatalogState.AVAILABLE));
        openFailedRecapChoice();
        callback(OWNER, lastButton("ai:pickrecap:"), 722);
        callback(OWNER, lastEditedButton(722, "ai:pickprofile:"), 722);
        callback(OWNER, lastEditedButton(722, "ai:oncemodels:"), 722);
        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(722),
                org.mockito.ArgumentMatchers.startsWith("No compatible text models"), any());
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), anyString(), any());
    }

    @Test
    void savedCredentialsAreManagedByChatButtons() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:keys");
        InlineKeyboardMarkup markup = lastMarkup();
        assertThat(markup.getKeyboard().stream().flatMap(List::stream)
                .map(button -> button.getText()).anyMatch(text -> text.contains("Fixture GPT · fixture"))).isTrue();
        assertThat(markup.getKeyboard().stream().flatMap(List::stream)
                .allMatch(button -> button.getWebApp() == null)).isTrue();
        assertThat(lastButton("ai:replace:openai:")).startsWith("ai:replace:openai:");
        assertThat(lastButton("ai:remove:openai:")).startsWith("ai:remove:openai:");
    }

    @Test
    void unsupportedLegacyProviderActionsAndWrongStageAreRejected() {
        beginSetup(OWNER);
        String nonce = lastButton("ai:issuer:").split(":")[2];
        callback(OWNER, "ai:summary:" + nonce);
        callback(OWNER, "ai:replace:unknown-provider");
        callback(OWNER, "ai:configure:unknown-provider:00000000-0000-0000-0000-000000000001");

        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("This action expired"), isNull());
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("AI analysis or this export is unavailable"), isNull());
        verify(adapter, never()).listTextModels(any());
    }

    @Test
    void longModelButtonLabelsAreShortenedByCodePoint() {
        var longName = "🙂fixture".repeat(10);
        var model = new AiProviders.Model(longName, 28_000, null, null);
        when(adapter.listTextModels(any())).thenReturn(List.of(model));
        beginSetup(OWNER);
        flow.message(message(OWNER, FAKE));
        awaitModels();

        String label = lastMarkup().getKeyboard().getFirst().getFirst().getText();
        assertThat(label).contains("…").doesNotContain(longName);
        assertThat(label.codePointCount(0, label.length())).isEqualTo(64);
    }

    @Test
    void recapStatusUsesActualSharedQueuePosition() throws Exception {
        var executor = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var running = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        Runnable blocker = () -> {
            running.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        executor.execute(blocker);
        executor.execute(blocker);
        try {
            assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
            executor.execute(() -> { }); // other work ahead in the same FIFO
            vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
            when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenReturn("Verified recap");
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("In the queue · No. 2"),
                    any(InlineKeyboardMarkup.class));
            release.countDown();
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER), eq("Verified recap"), any(InlineKeyboardMarkup.class));
        } finally {
            release.countDown();
        }
    }


    @Test
    void recapEditsOneStatusCardForProviderAndDeliveryWithoutFakeEta() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var providerStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doReturn(123).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessage(eq(OWNER), eq(123), anyString(), any())).thenReturn(true);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            providerStarted.countDown();
            assertThat(release.await(4, TimeUnit.SECONDS)).isTrue();
            return "Delivered without a time estimate";
        });
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(providerStarted.await(2, TimeUnit.SECONDS)).isTrue();
            // The async provider can enter before the initial Telegram card is sent.
            var calls = org.mockito.Mockito.mockingDetails(messenger).getInvocations();
            boolean providerWasInitial = calls.stream().anyMatch(inv -> inv.getMethod().getName().equals("sendAiStatusGetId")
                    && inv.getArgument(1, String.class).contains("Analyzing messages"));
            if (!providerWasInitial) {
                verify(messenger, timeout(2000)).tryEditMessage(eq(OWNER), eq(123),
                        org.mockito.ArgumentMatchers.argThat(value -> value != null
                                && value.contains("Analyzing messages") && !value.contains("%")), any());
            }
            release.countDown();
            verify(messenger, timeout(2000)).tryEditSensitiveText(eq(OWNER), eq(123),
                    eq("Delivered without a time estimate"),
                    org.mockito.ArgumentMatchers.argThat(keyboard -> keyboard.getKeyboard().stream()
                            .flatMap(List::stream).map(button -> button.getCallbackData().split(":")[1])
                            .toList().equals(List.of("another", "export", "pass"))));
            verify(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        } finally {
            release.countDown();
        }
    }


    @Test
    void openingOpenRouterCatalogAndImmediatelyTestingTheFreeModelSavesTheKey() {
        final String synthetic = "sk-or-v1-fixture_openrouter_credential123456";
        var registry = mock(AiProviders.class);
        var router = mock(AiProviders.Adapter.class);
        var freeModel = new AiProviders.Model("openrouter/free", 24576, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO);
        when(router.id()).thenReturn("openrouter");
        when(router.label()).thenReturn("OpenRouter");
        when(router.listTextCatalog(any())).thenReturn(new AiProviders.CatalogResult(List.of(freeModel),
                AiProviders.CatalogState.AVAILABLE));
        when(registry.get("openrouter")).thenReturn(router);
        when(registry.adapters()).thenReturn(List.of(router));
        var users = mock(BotUserUpserter.class);
        when(users.getLanguage(OWNER)).thenReturn(Optional.of("en"));
        flow.shutdown();
        flow = new BotAiFlow(vault, registry, messenger, new BotI18n(new BotI18nConfig().botMessageSource()),
                users, validationAdmission);

        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, synthetic))).isTrue();
        awaitModels();
        // A second catalog operation would now be throttled; the separate, first probe may start.
        when(validationAdmission.acquire(OWNER, "openrouter")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.WAIT, null));
        selectAndProbe(OWNER);
        verifySaved(OWNER);
        assertThat(vault.activeProfile(OWNER).orElseThrow().modelId()).isEqualTo("openrouter/free");
        verify(validationAdmission).acquire(OWNER, "openrouter");
        verify(validationAdmission).acquireProbe(OWNER, "openrouter");
        verify(router).probeRecap(any(), eq(freeModel));
    }


    @Test
    void failedDeliveryKeepsRecapStatusOnTheSameCardAndClearsCancelAction() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var workers = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var occupied = new CountDownLatch(2);
        var startRecap = new CountDownLatch(1);
        var enteredProvider = new CountDownLatch(1);
        var finishProvider = new CountDownLatch(1);
        var olderEditPending = new CountDownLatch(1);
        var finishOlderEdit = new CountDownLatch(1);
        var sending = new CountDownLatch(1);
        var finishSending = new CountDownLatch(1);
        var edits = new AtomicInteger();

        Runnable occupy = () -> {
            occupied.countDown();
            try {
                startRecap.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        workers.execute(occupy);
        workers.execute(occupy);
        org.mockito.Mockito.doReturn(135).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessage(eq(OWNER), eq(135), anyString(), any())).thenAnswer(call -> {
            if (edits.getAndIncrement() == 0) {
                olderEditPending.countDown();
                assertThat(finishOlderEdit.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return true;
        });
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            enteredProvider.countDown();
            assertThat(finishProvider.await(5, TimeUnit.SECONDS)).isTrue();
            return "Synthetic result";
        });
        when(messenger.sendSensitive(eq(OWNER), eq("Synthetic result"), any(InlineKeyboardMarkup.class))).thenAnswer(call -> {
            sending.countDown();
            assertThat(finishSending.await(5, TimeUnit.SECONDS)).isTrue();
            return false;
        });
        try {
            assertThat(occupied.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            startRecap.countDown();
            assertThat(enteredProvider.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(olderEditPending.await(2, TimeUnit.SECONDS)).isTrue();

            // Change the stage while an earlier Telegram edit is in flight.
            finishProvider.countDown();
            finishOlderEdit.countDown();
            assertThat(sending.await(2, TimeUnit.SECONDS)).isTrue();

            finishSending.countDown();
            verify(messenger, timeout(2000)).tryEditMessage(eq(OWNER), eq(135),
                    org.mockito.ArgumentMatchers.contains("Telegram didn’t confirm delivery"),
                    org.mockito.ArgumentMatchers.argThat(keyboard -> keyboard.getKeyboard().stream()
                            .flatMap(List::stream).map(button -> button.getCallbackData().split(":")[1])
                            .toList().equals(List.of("redeliver", "export"))));
            verify(messenger, never()).tryEditMessage(eq(OWNER), eq(135),
                    org.mockito.ArgumentMatchers.contains("Answer sent"), any());
            verify(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        } finally {
            startRecap.countDown();
            finishProvider.countDown();
            finishOlderEdit.countDown();
            finishSending.countDown();
        }
    }

    @Test
    void cancellingARecapEditsTheOldCardAndDoesNotDeliverTheAnswer() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var active = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doReturn(136).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessage(eq(OWNER), eq(136), anyString(), any())).thenReturn(true);
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            active.countDown();
            release.await(4, TimeUnit.SECONDS);
            return "Unexpected cancelled answer";
        });
        try {
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            assertThat(active.await(2, TimeUnit.SECONDS)).isTrue();
            var card = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
            verify(messenger).sendAiStatusGetId(eq(OWNER), anyString(), card.capture());
            callback(OWNER, card.getValue().getKeyboard().getFirst().getFirst().getCallbackData());
            release.countDown();
            verify(messenger, timeout(2000)).tryEditMessage(eq(OWNER), eq(136),
                    org.mockito.ArgumentMatchers.contains("cancelled"),
                    org.mockito.ArgumentMatchers.argThat(keyboard -> keyboard.getKeyboard().isEmpty()));
            verify(messenger, never()).sendSensitive(eq(OWNER), eq("Unexpected cancelled answer"), any(InlineKeyboardMarkup.class));
        } finally {
            release.countDown();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class, names = {"AUTH", "QUOTA"})
    void failedModelProbeDoesNotReplaceAnAlreadyVerifiedConnection(AiProviders.Error failure) {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var retained = vault.activeProfile(OWNER).orElseThrow().credential();
        byte[] replacement = bytes(REPLACEMENT);
        org.mockito.Mockito.doThrow(new AiProviders.Failure(failure)).when(adapter).probeRecap(
                org.mockito.AdditionalMatchers.aryEq(replacement), eq(MODEL));
        callback(OWNER, "ai:keys");
        callback(OWNER, lastButton("ai:replace:"));
        assertThat(flow.message(message(OWNER, REPLACEMENT))).isTrue();
        awaitModels();
        selectAndProbe(OWNER);
        if (failure == AiProviders.Error.AUTH) {
            verify(messenger, timeout(2000).times(2)).askSensitiveReply(eq(OWNER), anyString());
        } else {
            verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                    org.mockito.ArgumentMatchers.contains("quota"), any(InlineKeyboardMarkup.class));
        }
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential().revision()).isEqualTo(retained.revision());
    }


    @Test
    void cancelledRecapUpdatesItsCardEvenIfAnEarlierEditWasInFlight() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var provider = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var blockedEdit = new CountDownLatch(1);
        var releaseEdit = new CountDownLatch(1);
        var editCalls = new AtomicInteger();
        org.mockito.Mockito.doReturn(137).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessage(eq(OWNER), eq(137), anyString(), any())).thenAnswer(call -> {
            if (editCalls.incrementAndGet() == 1) {
                blockedEdit.countDown();
                assertThat(releaseEdit.await(4, TimeUnit.SECONDS)).isTrue();
                return false; // A transient Telegram rejection must not suppress the final state.
            }
            return true;
        });
        when(adapter.generateRecap(any(), eq(MODEL), anyString(), eq(EXPORT))).thenAnswer(call -> {
            provider.countDown();
            releaseProvider.await(4, TimeUnit.SECONDS);
            return "No answer after cancel";
        });
        var executor = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var workersReady = new CountDownLatch(2);
        var startRecap = new CountDownLatch(1);
        Runnable occupy = () -> {
            workersReady.countDown();
            try {
                startRecap.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        };
        executor.execute(occupy);
        executor.execute(occupy);
        try {
            assertThat(workersReady.await(2, TimeUnit.SECONDS)).isTrue();
            callback(OWNER, "ai:export:" + register(EXPORT));
            callback(OWNER, lastButton("ai:summary:"));
            startRecap.countDown();
            assertThat(provider.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(blockedEdit.await(2, TimeUnit.SECONDS)).isTrue();
            var card = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
            verify(messenger).sendAiStatusGetId(eq(OWNER), anyString(), card.capture());
            callback(OWNER, card.getValue().getKeyboard().getFirst().getFirst().getCallbackData());
            releaseEdit.countDown();
            releaseProvider.countDown();
            verify(messenger, timeout(2000)).tryEditMessage(eq(OWNER), eq(137),
                    org.mockito.ArgumentMatchers.contains("cancelled"),
                    org.mockito.ArgumentMatchers.argThat(keyboard -> keyboard.getKeyboard().isEmpty()));
            verify(messenger, never()).sendSensitive(eq(OWNER), eq("No answer after cancel"), any(InlineKeyboardMarkup.class));
        } finally {
            startRecap.countDown();
            releaseProvider.countDown();
            releaseEdit.countDown();
        }
    }


    @Test
    void serviceQueueCancellationIsOwnerBoundBeforeDispatch() {
        var quota = serviceAccess();
        callback(OWNER,"ai:export:"+register(EXPORT));
        callback(OWNER,lastButton("ai:summary:"));
        assertThat(flow.canCancel(OWNER)).isTrue();
        assertThat(flow.stopAnalysis(OWNER+1)).isNull();
        assertThat(quota.queued(OWNER)).isTrue();
        assertThat(flow.stopAnalysis(OWNER)).isEqualTo(BotAiFlow.CancelNotice.QUEUED);
        assertThat(flow.stopAnalysis(OWNER)).isNull();
        assertThat(flow.canCancel(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void serviceQueueDropsExpiredRequestsWithoutSpendingAndRespectsPacing() {
        var quota = serviceAccess();
        var gate = new RecapPacing(60,600000);
        gate.failed(Long.MAX_VALUE-600000, AiProviders.Error.QUOTA);
        org.springframework.test.util.ReflectionTestUtils.setField(flow,"pacing",gate);
        callback(OWNER,"ai:export:"+register(EXPORT));
        callback(OWNER,lastButton("ai:summary:"));
        flow.pumpRecaps();
        assertThat(quota.pending()).hasSize(1);
        jdbc.update("DELETE FROM ai_recap_recovery");
        flow.pumpRecaps();
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void freeLimitRespectsSalesAndNeverInventsAResetDate(boolean freeEnabled, boolean salesOpen) {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.recurringSalesOpen()).thenReturn(salesOpen);
        jdbc.update("UPDATE recap_plans SET enabled=? WHERE id='free'", freeEnabled);
        jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
        callback(OWNER, "ai:export:" + register(EXPORT));
        String text = "Free summaries are temporarily unavailable."
                + (salesOpen ? "" : "\nPaid subscriptions are coming soon.");
        verify(messenger).sendSensitive(eq(OWNER), eq(text), any());
        assertThat(currentActions()).contains(salesOpen ? "ai:plans" : "ai:pass")
                .doesNotContain(salesOpen ? "ai:pass" : "ai:plans");
        assertThat(quota.queued(OWNER)).isFalse();
    }

    @Test
    void exhaustedFreeBalanceOffersOpenPlansAndRechecksBalanceOnBackFromKeys() {
        serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,2000000000,10,0)", OWNER);
        callback(OWNER, "ai:export:" + register(EXPORT), 10);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(10),
                eq("❗ You’re out of free tokens.\n🕐 Resets at 18.05.2033 06:33 Moscow time."), any());
        assertThat(lastEditedButton(10, "ai:plans")).isEqualTo("ai:plans");
        callback(OWNER, lastEditedButton(10, "ai:pickrecap:"), 10);
        String back = latestBack(10);
        assertThat(back).startsWith("ai:profileback:");
        jdbc.update("UPDATE recap_free SET remaining=1 WHERE owner=?", OWNER);
        callback(OWNER, back, 10);
        assertThat(lastEditedButton(10, "ai:summary:")).isNotBlank();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void exhaustedPaidSubscriptionOffersUpgradeOnlyWhenAvailable(boolean upgrade) {
        serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        when(stars.hasUpgrade(OWNER)).thenReturn(upgrade);
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass(
                "paid", 2000000000, 0, 1024, List.of(new RecapPasses.Bucket(2000000000, 0)))));
        callback(OWNER, "ai:export:" + register(EXPORT), 10);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(10),
                eq(new BotI18n(new BotI18nConfig().botMessageSource())
                        .msg(java.util.Locale.ENGLISH, "bot.ai.paid_exhausted")), any());
        var calls = org.mockito.Mockito.mockingDetails(messenger).getInvocations();
        var keyboard = calls.stream().filter(call -> call.getMethod().getName().equals("tryEditMessageWithOutcome"))
                .map(call -> (InlineKeyboardMarkup) call.getArgument(3)).reduce((a, b) -> b).orElseThrow();
        var actions = keyboard.getKeyboard().stream().flatMap(List::stream)
                .map(InlineKeyboardButton::getCallbackData).toList();
        if (upgrade) assertThat(actions).contains("ai:upgrades");
        else assertThat(actions).doesNotContain("ai:upgrades", "ai:plans");
    }

    @Test
    void secondExportCannotReplaceAQueuedSummaryOrSpendItsBalance() {
        var quota = serviceAccess();
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        var first = quota.pending();
        assertThat(first).hasSize(1);
        callback(OWNER, "ai:export:" + register("Another export"));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("queue is busy"), isNull());
        assertThat(quota.pending()).isEqualTo(first);
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void exhaustedFreeAllowanceShowsRenewalAndComingSoonWithoutBuyButton() {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.recurringSalesOpen()).thenReturn(false);
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        callback(OWNER, "ai:pass");
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.argThat(
                text -> text.startsWith("Balance: 0 tokens\nNext balance reset: ") && text.endsWith("MSK")), any());
        assertThat(currentActions()).doesNotContain("ai:plans");
        callback(OWNER, "ai:export:" + register(EXPORT));
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("Subscription sales are temporarily unavailable"), any());
        assertThat(currentActions()).doesNotContain("ai:plans");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_jobs", Integer.class)).isZero();
    }

    @Test
    void serviceLastFreeSummaryOffersPlansAndStillAllowsIncludedQuestion() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,0,1,1)",OWNER);
        String export = register(EXPORT);
        callback(OWNER,"ai:export:"+export);
        callback(OWNER,lastButton("ai:summary:"));
        var cancellation = new java.util.concurrent.atomic.AtomicReference<>(BotAiFlow.CancelNotice.STARTED);
        when(messenger.tryEditSensitiveText(eq(OWNER), eq(901),
                org.mockito.ArgumentMatchers.contains("Balance: 0 tokens"), any())).thenAnswer(call -> {
                    cancellation.set(flow.stopAnalysis(OWNER));
                    return true;
                });
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(cancellation.get()).isNull();
        assertThat(quota.free(OWNER).remaining()).isZero();
        var keyboard = org.mockito.ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).tryEditSensitiveText(eq(OWNER), eq(901),
                org.mockito.ArgumentMatchers.contains("Balance: 0 tokens"), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().stream().flatMap(List::stream)
                .map(InlineKeyboardButton::getCallbackData)).contains("ai:plans:answer", "ai:pass:answer");
        callback(OWNER,lastButton("ai:another:"));
        assertThat(flow.message(message(OWNER,"What happened next?"))).isTrue();
        assertThat(quota.pending().getFirst().bonus()).isTrue();
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage WHERE kind='bonus'",Integer.class)).isOne();
    }

    @Test
    void balanceLookupFailureDoesNotMarkADeliveredAnswerAsFailed() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        String export = register(EXPORT);
        org.mockito.Mockito.doAnswer(call -> {
            org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"))
                    .when(passes).active(OWNER);
            return 901;
        }).when(messenger).sendSensitiveGetId(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("Synthetic answer"), any());
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.pendingExport(OWNER)).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
        assertThat(vault.answerMessage(OWNER, export)).isEqualTo(901);
        verify(messenger, never()).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("AI analysis or this export is unavailable"), any());
    }

    @Test
    void oneOffCatalogAdmissionDenialAndEmptyCatalogKeepTheRecapRecoverable() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        openFailedRecapChoice();
        when(validationAdmission.acquire(OWNER, "openai")).thenReturn(
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.SATURATED, null),
                new AiValidationAdmission.Decision(AiValidationAdmission.Status.ADMITTED, () -> { }));

        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("The AI queue is busy"), any());
        assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:resume:"))
                .noneMatch(a -> a.startsWith("ai:oncemodel:"));

        when(adapter.listTextCatalog(any(byte[].class))).thenReturn(
                new AiProviders.CatalogResult(List.of(), AiProviders.CatalogState.AVAILABLE));
        callback(OWNER, lastButton("ai:oncemodels:"));
        verify(adapter, timeout(2000)).listTextCatalog(any(byte[].class));
        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("No compatible text models"), any());
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).untilAsserted(
                () -> assertThat(currentActions()).anyMatch(a -> a.startsWith("ai:resume:"))
                        .noneMatch(a -> a.startsWith("ai:oncemodel:")));
        assertThat(vault.activeProfile(OWNER)).isPresent();
    }

    @Test
    void snapshotDownloadFailureEndsOnItsLoadingCard() throws Exception {
        org.mockito.Mockito.doReturn(717).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.readExportDocument(eq("broken-snapshot"), anyInt()))
                .thenThrow(new IllegalStateException("synthetic download failure"));

        openOfferedDocument(OWNER, "broken-snapshot");

        verify(messenger, timeout(2000)).tryEditMessageWithOutcome(eq(OWNER), eq(717), anyString(), any());
        assertThat(flow.isInteractive(OWNER)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_exports", Integer.class)).isZero();
    }

    @Test
    void forbiddenCatalogWithoutAdmissionEndsSetupWithoutSavingCandidate() {
        when(adapter.listTextCatalog(any(byte[].class))).thenReturn(
                new AiProviders.CatalogResult(List.of(), AiProviders.CatalogState.FORBIDDEN));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "validationAdmission", null);

        beginSetup(OWNER);
        assertThat(flow.message(message(OWNER, FAKE))).isTrue();

        verify(messenger, timeout(2000)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("does not allow this account"), any());
        assertThat(vault.credentials(OWNER)).isEmpty();
        verify(adapter, never()).probeRecap(any(), any());
    }

    @Test
    void backFollowsTheActualMenuProfileAndKeysPathOnEachMessage() {
        serviceAccess();
        var users = mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class);
        when(users.resolveLanguage(OWNER)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.recurringSalesOpen()).thenReturn(false);
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        var stars = new BotStars(null, passes, i18n, users, messenger, null, mock(RecapSubscriptions.class));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        var menu = new BotKeyboards(i18n);
        org.springframework.test.util.ReflectionTestUtils.setField(menu, "passes", passes);
        var buttons = menu.mainMenuKeyboard(com.tcleaner.core.BotLanguage.RU).getKeyboard().stream()
                .flatMap(List::stream).toList();
        assertThat(buttons).extracting(InlineKeyboardButton::getText)
                .containsExactly("⭐ Подписки", "📅 Расписание", "⚙️ Настройки", "👤 Поддержка");
        callback(OWNER, buttons.getFirst().getCallbackData(), 77);
        assertThat(latestBack(77)).isEqualTo(BotKeyboards.SETTINGS_BACK);
        callback(OWNER, "ai:pass", 78);
        callback(OWNER, "ai:keys", 79);
        assertThat(latestBack(79)).isEqualTo(ExportBot.CB_SETTINGS_OPEN);
        assertThat(latestBack(78)).isEqualTo(ExportBot.CB_SETTINGS_OPEN);
        when(passes.recurringSalesOpen()).thenReturn(true);
        stars.support(OWNER, "/terms", 77);
        assertThat(latestBack(77)).isEqualTo("ai:plans");
        callback(OWNER, latestBack(77), 77);
        assertThat(latestBack(77)).isEqualTo(BotKeyboards.SETTINGS_BACK);
    }

    @Test
    void expiredPreparedOfferCannotBindOrDownloadFromAnotherMessage() {
        String id = vault.prepareOffer(OWNER, bytes(EXPORT).length);
        jdbc.update("UPDATE ai_export_offers SET expires_at=0 WHERE id=?", id);
        callbackForDocument(OWNER, "ai:offer:" + id, "expired-file");
        assertThat(jdbc.queryForObject("SELECT message_id FROM ai_export_offers WHERE id=?", Integer.class, id))
                .isZero();
        verify(messenger, never()).readExportDocument(anyString(), anyInt());
        verify(messenger).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.startsWith("AI analysis or this export is unavailable"), isNull());
    }

    @Test
    void boundOfferRejectsAnotherDocumentAndMissingDocumentCannotBind() {
        String id = vault.prepareOffer(OWNER, bytes(EXPORT).length);
        callback(OWNER, "ai:offer:" + id);
        assertThat(jdbc.queryForObject("SELECT message_id FROM ai_export_offers WHERE id=?", Integer.class, id))
                .isZero();
        vault.bindOffer(OWNER, id, 11);
        callbackForDocument(OWNER, "ai:offer:" + id, "wrong-file");
        assertThat(vault.matchesDocument(OWNER, id, 11)).isTrue();
        assertThat(vault.matchesDocument(OWNER, id, 10)).isFalse();
        verify(messenger, never()).readExportDocument(anyString(), anyInt());
    }

    @Test
    void supportMenuResetsOnlyTheTextCardNavigationBeforeOpeningPlans() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        var msg = message(OWNER, "Support");
        when(msg.getMessageId()).thenReturn(77);
        var keyboard = InlineKeyboardMarkup.builder().keyboard(List.of(new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("Support").callbackData(BotKeyboards.FEEDBACK).build()))).build();
        when(msg.getReplyMarkup()).thenReturn(keyboard);
        callback(msg, "ai:plans");
        verify(stars).resetNavigation(OWNER, 77);
        verify(stars).subscription(OWNER, "ai:plans", 77);

        var document = message(OWNER, null);
        when(document.getMessageId()).thenReturn(78);
        when(document.getReplyMarkup()).thenReturn(keyboard);
        callback(document, "ai:plans");
        verify(stars, never()).resetNavigation(OWNER, 78);
        verify(stars).subscription(OWNER, "ai:plans");
    }

    @Test
    void recapNavigationRequiresATextCardWithAnExportButton() {
        serviceAccess();
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        String export = "ai:export:" + register(EXPORT);
        var row = new InlineKeyboardRow(InlineKeyboardButton.builder().text("Export").callbackData(export).build());
        var markup = InlineKeyboardMarkup.builder().keyboardRow(row).build();
        var card = message(OWNER, "Recap");
        when(card.getReplyMarkup()).thenReturn(markup);
        callback(card, "ai:plans");
        verify(stars).startFromRecap(eq(OWNER), eq(10), any());
        verify(stars).subscription(OWNER, "ai:plans", 10);

        var noExport = message(OWNER, "Recap");
        when(noExport.getReplyMarkup()).thenReturn(InlineKeyboardMarkup.builder().keyboardRow(
                new InlineKeyboardRow(InlineKeyboardButton.builder().text("Other").callbackData("ai:keys").build())).build());
        callback(noExport, "ai:upgrades");
        var missingKeyboard = message(OWNER, "Recap");
        callback(missingKeyboard, "ai:plans");
        var missingId = message(OWNER, "Recap");
        when(missingId.getMessageId()).thenReturn(null);
        when(missingId.getReplyMarkup()).thenReturn(markup);
        callback(missingId, "ai:plans");
        callback(card, "ai:plans:answer");
        verify(stars, org.mockito.Mockito.times(1)).startFromRecap(eq(OWNER), anyInt(), any());
        verify(stars).subscription(OWNER, "ai:upgrades", 10);
        verify(stars, org.mockito.Mockito.times(2)).subscription(OWNER, "ai:plans");
    }

    @Test
    void obsoleteActionsCannotCancelCurrentExportChoice() throws Exception {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        callback(OWNER, "ai:export:" + register(EXPORT), 712);
        String current = lastEditedButton(712, "ai:summary:");
        callback(OWNER, "ai:stopload:old", 712);
        callback(OWNER, "ai:cancelkey:old", 712);
        callback(OWNER, "ai:summary:old", 713);
        callback(OWNER, "ai:summary:old", 712);
        verify(messenger, org.mockito.Mockito.times(4)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("expired"), isNull());
        assertThat(lastEditedButton(712, "ai:summary:")).isEqualTo(current);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void staleKeyCancellationCannotDiscardCurrentSetup() {
        callback(OWNER, "ai:add", 712);
        String original = lastEditedButton(712, "ai:cancelkey:");
        callback(OWNER, "ai:add", 712);
        String current = lastEditedButton(712, "ai:cancelkey:");
        assertThat(current).isNotEqualTo(original);
        callback(OWNER, original, 712);
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("expired"), isNull());
        callback(OWNER, current, 712);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(712),
                org.mockito.ArgumentMatchers.contains("Manage API keys"), any());
        callback(OWNER, current, 712);
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER),
                org.mockito.ArgumentMatchers.contains("expired"), isNull());
        verify(adapter, never()).listTextCatalog(any());
    }

    private String latestBack(int card) {
        return org.mockito.Mockito.mockingDetails(messenger).getInvocations().stream()
                .filter(call -> List.of("editMessage", "tryEditMessageWithOutcome").contains(call.getMethod().getName()))
                .filter(call -> call.getArgument(1, Integer.class) == card)
                .map(call -> call.getArgument(3, InlineKeyboardMarkup.class))
                .reduce((a,b) -> b).orElseThrow().getKeyboard().getLast().getFirst().getCallbackData();
    }

    @Test
    void stalePlansOnDocumentExplainWhenBillingIsUnavailable() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        callback(message(OWNER, null), "ai:plans");
        var i18n = new BotI18n(new BotI18nConfig().botMessageSource());
        verify(messenger).sendSensitive(OWNER, i18n.msg(com.tcleaner.core.BotLanguage.EN, "bot.ai.sales_paused"), null);
    }

    @Test
    void openingPlansReusesTheProfileCard() {
        var users = mock(com.tcleaner.dashboard.service.ingestion.BotUserUpserter.class);
        when(users.resolveLanguage(OWNER)).thenReturn(com.tcleaner.core.BotLanguage.RU);
        var passes = mock(RecapPasses.class);
        when(passes.recurringEnabled()).thenReturn(true);
        var stars = new BotStars(null, passes, new BotI18n(new BotI18nConfig().botMessageSource()), users,
                messenger, null, mock(RecapSubscriptions.class));
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);
        callback(OWNER, "ai:plans", 77);
        verify(messenger).editMessage(eq(OWNER), eq(77), anyString(), any());
        verify(messenger, never()).trySendWithKeyboardOutcome(eq(OWNER), anyString(), any());
    }

    @Test
    void subscriptionCallbacksAreDelegatedWithTheirExactRoute() {
        var stars = mock(BotStars.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "stars", stars);

        for (String action : List.of("ai:plans", "ai:upgrades", "ai:plan:start", "ai:sub:manage")) {
            callback(OWNER, action);
            verify(stars).subscription(OWNER, action);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class, names = {"CONTEXT", "OUTPUT_LIMIT"})
    void shorterExportRechecksEntitlementAndOffersAvailablePurchaseOrSupport(AiProviders.Error error) throws Exception {
        var sources = mock(com.tcleaner.ai.AiShorterExportService.class);
        var producer = mock(ExportJobProducer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportSources", sources);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "exportJobs", producer);
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String id = register(EXPORT);
        var source = new com.tcleaner.ai.AiShorterExportService.Metadata("@fixture_channel", 7, 0, 0, null,
                "2020-01-01", "2020-01-31", null, null, true, null);
        when(sources.lookup(OWNER, id)).thenReturn(Optional.of(source));
        when(adapter.generateRecap(any(), eq(MODEL), eq("Fixture question"), eq(EXPORT)))
                .thenThrow(new AiProviders.Failure(error));
        callback(OWNER, "ai:export:" + id);
        callback(OWNER, legacyCustomAction());
        assertThat(flow.message(message(OWNER, "Fixture question"))).isTrue();
        awaitAnalysisWorkers();
        String smaller = lastButton("ai:smaller:");
        when(producer.historyLocked(OWNER)).thenReturn(true);
        callback(OWNER, smaller);
        String action = smaller + ":7d";
        assertThat(lastButton(action)).isEqualTo(action);
        when(producer.requiresPremium(eq(OWNER), anyString())).thenReturn(true);
        callback(OWNER, action);
        assertThat(lastButton("billing:")).isEqualTo("billing:support");

        var passes = paidAccess();
        callback(OWNER, action);
        assertThat(lastButton("ai:pass")).isEqualTo("ai:pass");
        when(passes.salesOpen()).thenReturn(false);
        org.mockito.Mockito.clearInvocations(messenger);
        callback(OWNER, action);
        assertThat(lastButton("billing:")).isEqualTo("billing:support");
        verify(producer, never()).enqueueShorter(anyLong(), anyLong(), any());
        var messages = new BotI18n(new BotI18nConfig().botMessageSource());
        String date = ExportAccess.firstFreeDate().format(BotInputParser.dateFormat());
        verify(messenger).sendSensitive(eq(OWNER),
                eq(messages.msg(java.util.Locale.ENGLISH, "bot.export.limit", date)), any());

        when(passes.recurringSalesOpen()).thenReturn(true);
        when(producer.requiresPremium(eq(OWNER), anyString())).thenReturn(false);
        when(producer.enqueueShorter(eq(OWNER), eq(OWNER), any())).thenThrow(new ExportAccess.PremiumRequired());
        callback(OWNER, action);
        assertThat(lastButton("ai:plans")).isEqualTo("ai:plans");
        verify(messenger).sendSensitive(eq(OWNER),
                eq(messages.msg(java.util.Locale.ENGLISH, "bot.export.subscription_limit", date)), any());
    }

    private RecapQuota queuedServiceRequest() {
        var quota = serviceAccess();
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(quota.pending()).hasSize(1);
        return quota;
    }

    @Test
    void queueSkipsDisabledServiceShutdownAndCancelledSnapshot() {
        flow.pumpRecaps();
        var quota = org.mockito.Mockito.spy(queuedServiceRequest());
        var snapshot = quota.pending();
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "quota", quota);
        org.mockito.Mockito.doReturn(snapshot).when(quota).pending();
        assertThat(quota.cancel(OWNER, snapshot.getFirst().id())).isTrue();
        flow.pumpRecaps();
        verify(quota).current(snapshot.getFirst());
        flow.shutdown();
        flow.pumpRecaps();
        verify(quota, org.mockito.Mockito.times(2)).pending();
        assertThat(quota.queued(OWNER)).isFalse();
    }

    @Test
    void pumpUsesTheLatestStatusReferenceEvenWithAnOlderQueueSnapshot() throws Exception {
        var quota = org.mockito.Mockito.spy(queuedServiceRequest());
        var snapshot = quota.pending();
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "quota", quota);
        org.mockito.Mockito.doReturn(snapshot).when(quota).pending();
        assertThat(quota.bindScreen(OWNER, snapshot.getFirst().id(), 631)).isTrue();
        when(messenger.tryEditSensitiveText(eq(OWNER), eq(631), anyString(), any())).thenReturn(true);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(631), anyString(), any());
        verify(messenger).tryEditSensitiveText(eq(OWNER), eq(631),
                org.mockito.ArgumentMatchers.argThat(text -> text.contains("Synthetic answer")
                        && !text.contains("Balance:")), any());
        assertThat(quota.pendingExport(OWNER)).isEmpty();
    }

    @Test
    void manualQueueAndItsCancellationReuseTheExistingModeCard() {
        var quota = serviceAccess();
        callback(OWNER, "ai:export:" + register(EXPORT), 635);
        callback(OWNER, lastEditedButton(635, "ai:summary:"), 635);
        assertThat(quota.pending().getFirst().screen()).isEqualTo(635);
        verify(messenger, never()).sendAiStatusGetId(eq(OWNER), eq("🕐 In the queue…"), any());
        callback(OWNER, lastEditedButton(635, "ai:dequeue:"), 635);
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(635), anyString(),
                org.mockito.ArgumentMatchers.argThat(keys -> keys.getKeyboard().isEmpty()));
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void replacementStatusRemainsBoundWhileTheServiceProviderIsRunning() throws Exception {
        var quota = serviceAccess();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("provider was not released");
            return new com.tcleaner.ai.OpenAiRecapService.Result("Replacement status answer", 40000, 30000, 123);
        }).when(luna).generateService(anyString(), anyString(), any());
        callback(OWNER, "ai:export:" + register(EXPORT), 636);
        String summary = lastEditedButton(636, "ai:summary:");
        when(messenger.tryEditMessageWithOutcome(eq(OWNER), eq(636), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        org.mockito.Mockito.doReturn(637, 638).when(messenger).sendAiStatusGetId(eq(OWNER), anyString(), any());
        when(messenger.tryEditMessageWithOutcome(eq(OWNER), eq(637), anyString(), any()))
                .thenReturn(BotMessenger.EditOutcome.PERMANENT_FAILURE);
        callback(OWNER, summary, 636);
        assertThat(quota.pending().getFirst().screen()).isEqualTo(637);
        try {
            flow.pumpRecaps();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(quota.pending().getFirst().screen()).isEqualTo(638);
            verify(messenger).deleteSensitiveMessage(OWNER, 637);
        } finally {
            release.countDown();
        }
        awaitAnalysisWorkers();
        verify(messenger).deleteSensitiveMessage(OWNER, 638);
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void queuedCancellationRemovesTheReplacementWaitingCard() {
        var quota = serviceAccess();
        org.mockito.Mockito.doReturn(632).when(messenger)
                .sendAiStatusGetId(eq(OWNER), eq("🕐 In the queue…"), any());
        when(messenger.deleteSensitiveMessage(OWNER, 632)).thenReturn(false);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        assertThat(quota.pending().getFirst().screen()).isEqualTo(632);
        assertThat(flow.stopAnalysis(OWNER)).isEqualTo(BotAiFlow.CancelNotice.QUEUED);
        verify(messenger, timeout(2000)).removeInlineKeyboard(OWNER, 632);
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void queueDoesNotLeaveAReplacementCardIfCancelledWhileTelegramSendsIt() {
        var quota = serviceAccess();
        when(messenger.sendAiStatusGetId(eq(OWNER), eq("🕐 In the queue…"), any())).thenAnswer(call -> {
            quota.cancelPending(OWNER);
            return 633;
        });
        when(messenger.deleteSensitiveMessage(OWNER, 633)).thenReturn(false);
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        verify(messenger).removeInlineKeyboard(OWNER, 633);
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void restartedRunningJobReplacesItsWaitingTextAndReleasesTheHold() {
        var quota = queuedServiceRequest();
        var entry = quota.pending().getFirst();
        assertThat(quota.bindScreen(OWNER, entry.id(), 634)).isTrue();
        quota.reserve(entry, 500);
        flow.pumpRecaps();
        verify(messenger).tryEditMessageWithOutcome(eq(OWNER), eq(634),
                org.mockito.ArgumentMatchers.contains("analysis limit"), any());
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void queueCancelsMissingRecoveryWithoutCharging() {
        var quota = queuedServiceRequest();
        jdbc.update("DELETE FROM ai_recap_recovery WHERE owner=?", OWNER);
        flow.pumpRecaps();
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void busyServiceSkipsQueueReadUntilCapacityReturns() throws Exception {
        var quota = org.mockito.Mockito.spy(queuedServiceRequest());
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "quota", quota);
        var pool = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "managedRequests");
        var occupied = new CountDownLatch(2);
        var resume = new java.util.concurrent.CompletableFuture<Void>();
        try {
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    occupied.countDown();
                    resume.join();
                });
            }
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            flow.pumpRecaps();
            verify(quota, never()).pending();
        } finally {
            resume.complete(null);
        }
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> pool.getActiveCount() == 0);
        flow.pumpRecaps();
        verify(quota).pending();
        awaitWorkers("managedRequests");
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
    }

    @Test
    void queueRechecksSubscriptionAndHandlesConcurrentCancellation() {
        var quota = org.mockito.Mockito.spy(serviceAccess());
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "quota", quota);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        jdbc.update("INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id) VALUES ('original',42,99,20,1048575,unixepoch(),20,'original-charge',unixepoch()+500,NULL)");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("original", 2000000000, 3, 1024)));
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        assertThat(quota.pending()).singleElement().extracting(RecapQuota.Entry::order).isEqualTo("original");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("replacement", 2000000000, 3, 1024)));
        String id = quota.pending().getFirst().id();
        org.mockito.Mockito.doAnswer(call -> {
            jdbc.update("DELETE FROM recap_jobs WHERE id=?", id);
            return call.callRealMethod();
        }).when(quota).cancel(OWNER, id);
        flow.pumpRecaps();
        verify(quota).cancel(OWNER, id);
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isZero();
    }

    @Test
    void pacedProviderFailureReleasesPointsAndReportsBackoff() throws Exception {
        var quota = queuedServiceRequest();
        var pacing = mock(RecapPacing.class);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "pacing", pacing);
        when(pacing.admit(anyLong())).thenReturn(false, true);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            throw new AiProviders.Failure(AiProviders.Error.TIMEOUT);
        }).when(luna).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        assertThat(quota.queued(OWNER)).isTrue();
        verify(luna, never()).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        verify(pacing).failed(anyLong(), eq(AiProviders.Error.TIMEOUT));
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void queuedOwnersBehindEightBusyConversationsStillRunAndPayOnce() throws Exception {
        var quota = serviceAccess();
        var locks = new java.util.ArrayList<java.util.concurrent.locks.ReentrantLock>();
        for (long owner = 100; owner < 116; owner++) {
            var id = vault.register(owner, bytes(EXPORT));
            quota.enqueue(owner, quota.free(owner), id, "Summarize", new AiProviders.Model("managed",
                    RecapQuota.MAX_BYTES, null, null), false, false, 1, 0);
        }
        try {
            for (long owner = 100; owner < 108; owner++) {
                locks.add(org.springframework.test.util.ReflectionTestUtils.invokeMethod(flow, "lockOwner", owner));
            }
            java.util.concurrent.CompletableFuture.runAsync(flow::pumpRecaps).get(5, TimeUnit.SECONDS);
            awaitWorkers("managedRequests");
            assertThat(quota.free(108).remaining()).isEqualTo(9);
            assertThat(quota.free(100).remaining()).isEqualTo(10);
        } finally {
            for (int i = 0; i < locks.size(); i++) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(flow, "unlockOwner", 100L + i, locks.get(i));
            }
        }
        for (int cycle = 0; cycle < 20 && !quota.pending().isEmpty(); cycle++) {
            flow.pumpRecaps();
            awaitWorkers("managedRequests");
        }
        assertThat(quota.pending()).isEmpty();
        for (long owner = 100; owner < 116; owner++) {
            assertThat(quota.free(owner).remaining()).as("owner %d", owner).isEqualTo(9);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"active", "disabled", "changed", "paused", "newer", "counting"})
    void automaticRecapBindsOnceAndDoesNotWaitForPersonalRequests(String state) throws Exception {
        var quota = serviceAccess();
        jdbc.execute("CREATE TABLE chat_subscriptions(id INTEGER PRIMARY KEY,bot_user_id INTEGER,status TEXT,last_run_at TEXT,dispatch_revoked BOOLEAN NOT NULL DEFAULT FALSE)");
        var service = mock(com.tcleaner.dashboard.service.subscription.SubscriptionService.class);
        var run = java.time.Instant.parse("2026-03-01T04:30:00Z");
        jdbc.update("INSERT INTO chat_subscriptions(id,bot_user_id,status,last_run_at) VALUES (7,42,'ACTIVE',datetime(?,'unixepoch'))", run.getEpochSecond());
        var row = com.tcleaner.dashboard.domain.ChatSubscription.builder().id(7L).botUserId(OWNER)
                .status(com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE).lastRunAt(run).build();
        when(service.findOwned(OWNER, 7L)).thenReturn(Optional.of(row));
        var producer = new ExportJobProducer(null, null, "queue", null, null, null);
        var schedules = new ScheduledRecaps(jdbc, vault, service, producer);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        schedules.save(OWNER, 7, null, null, "Only decisions");
        jdbc.update("UPDATE ai_schedules SET enabled_at=?", run.getEpochSecond() - 1);
        String task = producer.subscriptionTaskId(OWNER, 7, "2026-03-01T04:30:00");
        assertThat(schedules.claim(OTHER, 7, task)).isEmpty();
        assertThat(schedules.claim(OWNER, 7, "unrelated")).isEmpty();
        var offer = vault.offer(OWNER, 51, bytes(EXPORT).length);
        when(messenger.readExportDocument(eq("document"), anyInt())).thenReturn(bytes(EXPORT));
        var executor = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        var busy = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        for (int i = 0; i < 2; i++) executor.submit(() -> {
            busy.countDown();
            return release.await(10, TimeUnit.SECONDS);
        });
        try {
            assertThat(busy.await(2, TimeUnit.SECONDS)).isTrue();
            flow.scheduleRecap(OWNER, 7, task, offer, 51, "document");
            flow.scheduleRecap(OWNER, 7, task, offer, 51, "document");
            awaitWorkers("scheduledDownloads");
            verify(messenger).readExportDocument("document", bytes(EXPORT).length);
            assertThat(quota.pending()).hasSize(1);
            assertThat(vault.recovery(OWNER, quota.pending().getFirst().id()).orElseThrow().instruction())
                    .isEqualTo("Only decisions");
            var luna = (com.tcleaner.ai.OpenAiRecapService)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
            var generatedAfterRevocation = new java.util.concurrent.atomic.AtomicBoolean();
            switch (state) {
                case "counting" -> org.mockito.Mockito.doAnswer(call -> {
                    schedules.disable(OWNER, 7, schedules.settings(OWNER, 7).orElseThrow().revision());
                    call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
                    generatedAfterRevocation.set(true);
                    return new com.tcleaner.ai.OpenAiRecapService.Result("Unexpected answer", 40000, 30000, 123);
                }).when(luna).generateService(anyString(), anyString(), any());
                case "disabled" -> schedules.disable(OWNER, 7, schedules.settings(OWNER, 7).orElseThrow().revision());
                case "changed" -> schedules.save(OWNER, 7, schedules.settings(OWNER, 7).orElseThrow().revision(),
                        null, "New instructions");
                case "paused" -> jdbc.update("UPDATE chat_subscriptions SET status='PAUSED'");
                case "newer" -> jdbc.update("UPDATE chat_subscriptions SET last_run_at=datetime(last_run_at,'+1 day')");
            }
            flow.pumpRecaps();
            awaitWorkers("managedRequests");
            assertThat(generatedAfterRevocation).isFalse();
            verify(luna, org.mockito.Mockito.times("active".equals(state) || "counting".equals(state) ? 1 : 0))
                    .generateService(anyString(), anyString(), any());
            assertThat(quota.free(OWNER).remaining()).isEqualTo("active".equals(state) ? 9 : 10);
            assertThat(quota.pending()).isEmpty();
        } finally {
            release.countDown();
        }
    }

    @Test
    void scheduledResultIsKeptForWorkerWithoutChatMessages() throws Exception {
        serviceAccess();
        vault.saveConnection(OWNER, "openai", null, bytes(FAKE), MODEL);
        var chosen = vault.connections(OWNER).getFirst();
        var schedules = mock(ScheduledRecaps.class);
        var results = mock(ScheduledResultStore.class);
        var settings = new ScheduledRecaps.Settings("rev", chosen.id(), false, java.time.Instant.EPOCH);
        when(schedules.current(OWNER, new ScheduledRecaps.Dispatch("rev", 0))).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", results);
        when(schedules.instruction(eq(OWNER), eq(7L), eq(settings), anyString())).thenAnswer(call -> call.getArgument(3));
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenReturn("Scheduled answer");
        String id = vault.register(OWNER, bytes(EXPORT));
        when(results.contains(OWNER, id)).thenReturn(true);
        when(results.readyByExport(eq(OWNER), eq(id), anyString())).thenReturn(true);
        flow.start(OWNER, 7L, "scheduled", id, bytes(EXPORT).length, settings);
        awaitAnalysisWorkers();
        String delivery = vault.pendingDelivery(OWNER, id).orElseThrow();
        verify(results).readyByExport(OWNER, id, delivery);
        assertThat(vault.unsentAnswer(OWNER, delivery)).contains("Scheduled answer");
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        verify(messenger, never()).sendAiStatusGetId(anyLong(), anyString(), any());
    }

    @Test
    void scheduledPersonalKeyIsPinnedWithoutChangingTheGlobalDefaultOrFallingBack() throws Exception {
        var quota = serviceAccess();
        vault.saveConnection(OWNER, "openai", null, bytes(FAKE), MODEL);
        vault.saveConnection(OWNER, "openai", null, bytes(REPLACEMENT), MODEL);
        var chosen = vault.connections(OWNER).getLast();
        var schedules = mock(ScheduledRecaps.class);
        var settings = new ScheduledRecaps.Settings("rev", chosen.id(), false, java.time.Instant.EPOCH);
        when(schedules.current(OWNER, new ScheduledRecaps.Dispatch("rev", 0))).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        when(schedules.claim(eq(OWNER), eq(7L), anyString())).thenReturn(Optional.of(settings));
        when(schedules.instruction(eq(OWNER), eq(7L), eq(settings), anyString())).thenAnswer(call -> call.getArgument(3));
        when(messenger.readExportDocument(eq("document"), anyInt())).thenAnswer(call -> bytes(EXPORT));
        when(adapter.generateRecap(any(), any(), anyString(), eq(EXPORT))).thenAnswer(call -> {
            assertThat((byte[]) call.getArgument(0)).isEqualTo(bytes(REPLACEMENT));
            assertThat(AiAnalysis.isBrief(call.getArgument(2))).isTrue();
            return "Scheduled answer";
        });
        String offer = vault.offer(OWNER, 61, bytes(EXPORT).length);
        flow.scheduleRecap(OWNER, 7, "first", offer, 61, "document");
        awaitWorkers("scheduledDownloads");
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), eq("Scheduled answer"), any(InlineKeyboardMarkup.class));
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential()).isNotEqualTo(chosen.credential());
        vault.delete(OWNER, "openai", chosen.credential().revision());
        flow.scheduleRecap(OWNER, 7, "second", vault.offer(OWNER, 62, bytes(EXPORT).length), 62, "document");
        awaitWorkers("scheduledDownloads");
        verify(adapter).generateRecap(any(), any(), anyString(), eq(EXPORT));
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void renamingWorksOnlyForTheOwnersSavedRevisionAndDoesNotNeedTheSecret() {
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var key = vault.connections(OWNER).getFirst();
        String action = "ai:rename:" + key.credential().revision();
        callback(OTHER, action);
        verify(messenger, never()).askSensitiveReply(eq(OTHER), anyString());

        callback(OWNER, "ai:keys");
        assertThat(lastButton("ai:rename:")).isEqualTo(action);
        when(messenger.askSensitiveReply(eq(OWNER), anyString())).thenReturn(0, 99);
        callback(OWNER, action);
        assertThat(flow.message(message(OWNER, "Ignored"))).isFalse();
        callback(OWNER, action);
        assertThat(flow.message(message(OWNER, "x".repeat(33)))).isTrue();
        assertThat(vault.connections(OWNER)).containsExactly(key);
        assertThat(flow.message(message(OWNER, "Work"))).isTrue();
        assertThat(vault.connections(OWNER).getFirst().label()).isEqualTo("Work");
        assertThat(vault.activeProfile(OWNER).orElseThrow().credential()).isEqualTo(key.credential());
        verify(adapter, never()).listTextModels(any());
    }

    @Test
    void scheduledServiceCallsRespectFreePauseBusyOwnerAndRevokedDefault() throws Exception {
        var quota = serviceAccess();
        var schedules = mock(ScheduledRecaps.class);
        var settings = new ScheduledRecaps.Settings("version", null, false, java.time.Instant.EPOCH);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        when(schedules.claim(eq(OWNER), eq(7L), anyString())).thenReturn(Optional.of(settings));
        when(schedules.instruction(eq(OWNER), eq(7L), eq(settings), anyString())).thenAnswer(call -> call.getArgument(3));
        when(messenger.readExportDocument(eq("document"), anyInt())).thenAnswer(call -> bytes(EXPORT));
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");

        jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        flow.scheduleRecap(OWNER, 7, "paused", vault.offer(OWNER, 71, bytes(EXPORT).length), 71, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).isEmpty();
        jdbc.update("UPDATE recap_plans SET enabled=1 WHERE id='free'");
        String export = register(EXPORT);
        quota.enqueue(OWNER, quota.free(OWNER), export, "Summarize", new AiProviders.Model("managed",
                RecapQuota.MAX_BYTES, null, null), false, false, 1, 0);
        flow.scheduleRecap(OWNER, 7, "busy", vault.offer(OWNER, 72, bytes(EXPORT).length), 72, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).hasSize(1);
        assertThat(quota.cancelPending(OWNER)).contains(0);

        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        vault.revokeVerification(OWNER, vault.activeProfile(OWNER).orElseThrow().credential());
        flow.scheduleRecap(OWNER, 7, "revoked", vault.offer(OWNER, 73, bytes(EXPORT).length), 73, "document");
        awaitWorkers("scheduledDownloads");
        flow.pumpRecaps();
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        verify(luna, never()).generateService(anyString(), anyString(), any());
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
    }

    @Test
    void scheduledServiceRoutesUseTheBalanceCeilingAndRejectUnavailableService() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        var schedules = mock(ScheduledRecaps.class);
        var settings = new ScheduledRecaps.Settings("version", null, false, java.time.Instant.EPOCH);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        when(schedules.claim(eq(OWNER), eq(7L), anyString())).thenReturn(Optional.of(settings));
        when(schedules.instruction(eq(OWNER), eq(7L), eq(settings), anyString())).thenAnswer(call -> call.getArgument(3));
        when(messenger.readExportDocument(eq("document"), anyInt())).thenAnswer(call -> bytes(EXPORT));
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('legacy-auto',42,99,20,1048575,unixepoch(),20,'legacy-charge',unixepoch()+500,NULL),
                       ('paid-auto',42,100,20,1048575,unixepoch(),20,'paid-charge',unixepoch()+1000,'start')
                """);
        when(luna.enabled()).thenReturn(false);
        flow.scheduleRecap(OWNER, 7, "disabled", vault.offer(OWNER, 81, bytes(EXPORT).length), 81, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).isEmpty();
        when(luna.enabled()).thenReturn(true);
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("legacy-auto", 0, 20, 1)));
        flow.scheduleRecap(OWNER, 7, "free-first", vault.offer(OWNER, 85, bytes(EXPORT).length), 85, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).singleElement().extracting(RecapQuota.Entry::order).isEqualTo(RecapPasses.FREE);
        assertThat(quota.cancelPending(OWNER)).contains(0);
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        flow.scheduleRecap(OWNER, 7, "too-large", vault.offer(OWNER, 82, bytes(EXPORT).length), 82, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).isEmpty();

        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("legacy-auto", 0, 20, 1048575)));
        flow.scheduleRecap(OWNER, 7, "legacy", vault.offer(OWNER, 83, bytes(EXPORT).length), 83, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).singleElement().extracting(RecapQuota.Entry::ceiling).isEqualTo(1);
        assertThat(quota.cancelPending(OWNER)).contains(0);

        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid-auto", 0, 20, 1048575)));
        // A disabled free plan must not hide an active paid subscription, even with unused free balance.
        jdbc.update("UPDATE recap_free SET remaining=10 WHERE owner=?", OWNER);
        jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        flow.scheduleRecap(OWNER, 7, "paid", vault.offer(OWNER, 84, bytes(EXPORT).length), 84, "document");
        awaitWorkers("scheduledDownloads");
        assertThat(quota.pending()).singleElement().extracting(RecapQuota.Entry::ceiling).isEqualTo(12);
        verify(messenger, never()).sendAiStatusGetId(eq(OWNER), anyString(), any());
        verify(messenger, never()).sendSensitive(eq(OWNER), eq("🕐 In the queue…"), any());
    }

    @Test
    void unlimitedProfileHasNoCountOrDateWithOrWithoutRecurringProvider() throws Exception {
        serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var unlimited = Optional.of(new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES));
        when(passes.god(OWNER)).thenReturn(true);
        when(passes.active(OWNER)).thenReturn(unlimited);
        when(passes.access(OWNER)).thenReturn(unlimited);
        callback(OWNER, "ai:pass");
        when(passes.recurringEnabled()).thenReturn(false);
        callback(OWNER, "ai:pass");
        verify(messenger, org.mockito.Mockito.times(2)).sendSensitive(eq(OWNER), eq("∞"), any());
        when(passes.generateGod(eq(OWNER), anyString(), anyString(), any())).thenReturn("Synthetic answer");
        callback(OWNER, "ai:export:" + register(EXPORT));
        callback(OWNER, lastButton("ai:summary:"));
        awaitAnalysisWorkers();
        verify(passes).generateGod(eq(OWNER), anyString(), anyString(), any());
        verify(passes, never()).generateFree(eq(OWNER), anyString(), anyString(), any());
    }

    @Test
    void grantDuringTokenCountOverridesAnIncreasedQuestionQuote() throws Exception {
        var quota = serviceAccess();
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var paid = new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES);
        when(passes.active(OWNER)).thenReturn(Optional.of(paid));
        quota.enqueue(OWNER, paid, register(EXPORT), "Question", MODEL, true, false, 1, 0, null, true);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            jdbc.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(?,'admin',1)", OWNER);
            call.getArgument(2, java.util.function.IntConsumer.class).accept(100000);
            return new com.tcleaner.ai.OpenAiRecapService.Result("Answer", 100000, 0, 1);
        }).when(luna).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        verify(messenger).sendSensitive(eq(OWNER), org.mockito.ArgumentMatchers.contains("Answer"), any());
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
    }

    @Test
    void revokedUnlimitedQueuedJobCannotSpendAReplacementPaidPass() {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var paid = new RecapPasses.Pass("new", 2000000000, 9, RecapQuota.MAX_BYTES,
                List.of(new RecapPasses.Bucket(2000000000, 9)));
        when(passes.active(OWNER)).thenReturn(Optional.of(paid));
        var god = new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES);
        quota.enqueue(OWNER, god, register(EXPORT), "Question", MODEL, true, false, 12, 0);
        flow.pumpRecaps();
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
    }

    @Test
    void queuedGiftUsesNewPaidBucketAfterExpiryButLegacyOrderCannotSwitch() throws Exception {
        var quota = serviceAccess();
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('new',42,100,100,1048575,unixepoch(),9,'receipt',unixepoch()+5000,'start'),
                       ('old',42,100,100,1048575,unixepoch(),1,'old',unixepoch()-1,NULL)
                """);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var paid = new RecapPasses.Pass("new", 2000000000, 9, RecapQuota.MAX_BYTES,
                List.of(new RecapPasses.Bucket(2000000000, 9)));
        when(passes.active(OWNER)).thenReturn(Optional.of(paid));
        var legacy = new RecapPasses.Pass("old", 123, 1, RecapQuota.MAX_BYTES);
        quota.enqueue(OWNER, legacy, register(EXPORT), "Question", MODEL, true, false, 1, 0);
        flow.pumpRecaps();
        assertThat(quota.queued(OWNER)).isFalse();
        var gift = new RecapPasses.Pass("grant:old", 123, 5, RecapQuota.MAX_BYTES);
        assertThat(quota.legacy(gift)).isFalse();
        quota.enqueue(OWNER, gift, register(EXPORT), "Question", MODEL, true, false, 5, 0);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='new'", Integer.class)).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='old'", Integer.class)).isOne();
    }

    private ScheduledResultStore startSilent(String export) {
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/scheduled-result.sql"),
                new ClassPathResource("db/changelog/scheduled-result-retry.sql"),
                new ClassPathResource("db/changelog/scheduled-result-offered.sql")).execute(jdbc.getDataSource());
        var results = new ScheduledResultStore(jdbc);
        results.create(OWNER, "silent", 7, "r", 0, export);
        var schedules = mock(ScheduledRecaps.class);
        var settings = new ScheduledRecaps.Settings("r", null, false, java.time.Instant.EPOCH);
        when(schedules.current(eq(OWNER), any())).thenReturn(true);
        when(schedules.instruction(eq(OWNER), eq(7L), eq(settings), anyString())).thenReturn("Summary");
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "schedules", schedules);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", results);
        flow.start(OWNER, 7, "silent", export, bytes(EXPORT).length, settings);
        return results;
    }

    @Test
    void scheduledSummaryGrantedGodModeInQueueStaysFreeThroughDeliveryAfterRevocation() throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        assertThat(quota.pending().getFirst().order()).isEqualTo(RecapPasses.FREE);
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(?,'admin',1)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES)));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var ready = results.find(OWNER, "silent").orElseThrow();
        assertThat(ready.status()).isEqualTo("ready");
        assertThat(jdbc.queryForObject("SELECT order_id FROM recap_jobs WHERE owner=?", String.class, OWNER))
                .isEqualTo(RecapPasses.GOD);
        jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", OWNER);
        assertThat(quota.delivered(OWNER, export, ready.deliveryId())).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recap_usage", Integer.class)).isZero();
    }

    @Test
    void scheduledSummaryLosingGodModeBeforeStartUsesAnAvailableFreeSummary() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(?,'admin',1)", OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES)));
        String export = register(EXPORT);
        var results = startSilent(export);
        assertThat(quota.pending().getFirst().order()).isEqualTo(RecapPasses.GOD);
        jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.empty());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var ready = results.find(OWNER, "silent").orElseThrow();
        assertThat(ready.status()).isEqualTo("ready");
        assertThat(quota.delivered(OWNER, export, ready.deliveryId())).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
        assertThat(quota.bonus(OWNER, export)).isTrue();
    }

    @Test
    void scheduledEmptyBalanceFailsWithoutRetryOrCharge() {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.empty());
        jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
        String export = register(EXPORT);
        var result = startSilent(export).find(OWNER, "silent").orElseThrow();
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.errorCode()).isEqualTo("tokens_exhausted");
        assertThat(result.retryId()).isNull();
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(quota.pending()).isEmpty();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void scheduledEmptyPaidBalanceIsReportedWithoutRetry() {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 0, 1048575)));
        var result = startSilent(register(EXPORT)).find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("tokens_exhausted");
        assertThat(result.retryId()).isNull();
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void scheduledDisabledFreeAccessIsNotReportedAsEmptyBalance() {
        serviceAccess();
        jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
        assertThatThrownBy(() -> startSilent(register(EXPORT))).isInstanceOf(AiVault.Unavailable.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"free", "revokedInQueue", "revokedDuringCount"})
    void scheduledBalanceDepletedWhileQueuedFailsWithoutRetryOrCharge(String scenario) throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        if (!scenario.equals("free")) {
            jdbc.update("INSERT INTO export_premium(owner,actor,god_mode) VALUES(?,'admin',1)", OWNER);
            var god = new RecapPasses.Pass(RecapPasses.GOD, 0, Integer.MAX_VALUE, RecapQuota.MAX_BYTES);
            when(passes.active(OWNER)).thenAnswer(call ->
                    jdbc.queryForObject("SELECT god_mode FROM export_premium WHERE owner=?", Boolean.class, OWNER)
                            ? Optional.of(god) : Optional.empty());
        }
        String export = register(EXPORT);
        var results = startSilent(export);
        assertThat(quota.pending().getFirst().order())
                .isEqualTo(scenario.equals("free") ? RecapPasses.FREE : RecapPasses.GOD);
        jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
        if (scenario.equals("revokedInQueue")) {
            jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", OWNER);
        } else if (scenario.equals("revokedDuringCount")) {
            var luna = (com.tcleaner.ai.OpenAiRecapService)
                    org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
            org.mockito.Mockito.doAnswer(call -> {
                jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", OWNER);
                call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
                throw new AssertionError("Generation must stop when the reservation fails");
            }).when(luna).generateService(anyString(), anyString(), any());
        }
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.errorCode()).isEqualTo("tokens_exhausted");
        assertThat(result.retryId()).isNull();
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void duplicateScheduledStartsPreserveQueuedAndDeliveredAnswers() throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        var settings = new ScheduledRecaps.Settings("r", null, false, java.time.Instant.EPOCH);
        var original = quota.pending().getFirst();
        assertThatThrownBy(() -> flow.start(OWNER, 7, "silent", export, bytes(EXPORT).length, settings))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThat(quota.pending()).containsExactly(original);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var ready = results.find(OWNER, "silent").orElseThrow();
        assertThat(ready.status()).isEqualTo("ready");
        assertThatThrownBy(() -> flow.start(OWNER, 7, "silent", export, bytes(EXPORT).length, settings))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThat(vault.pendingDelivery(OWNER, export)).contains(ready.deliveryId());
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
    }

    @Test
    void busyScheduledPersonalProfileKeepsItsOwnRecoveryAndLeavesQueueIntact() {
        var quota = serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        String other = register("Already queued");
        quota.enqueue(OWNER, quota.free(OWNER), other, "Other question", MODEL, false, false, 1, 0);
        String export = register(EXPORT);
        var result = startSilent(export).find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("error_overload");
        var recovery = vault.recovery(OWNER, result.retryId()).orElseThrow();
        assertThat(recovery.exportId()).isEqualTo(export);
        assertThat(recovery.provider()).isEqualTo("openai");
        assertThat(quota.queuedExport(OWNER, other)).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void nonSilentScheduledStartReportsBusyWithoutReplacingTheQueue() {
        var quota = serviceAccess();
        String export = register(EXPORT);
        startSilent(export);
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", null);
        String other = register("Other export");
        flow.start(OWNER, 7, "other", other, bytes(EXPORT).length,
                new ScheduledRecaps.Settings("r", null, false, java.time.Instant.EPOCH));
        assertThat(quota.queuedExport(OWNER, export)).isTrue();
        assertThat(quota.queuedExport(OWNER, other)).isFalse();
        verify(messenger).sendSensitive(eq(OWNER), anyString(), isNull());
    }

    @Test
    void nonSilentScheduledStartRejectsOversizeAndFullQueue() {
        var quota = serviceAccess();
        String export = register(EXPORT);
        startSilent(export);
        assertThat(quota.cancelPending(OWNER)).isPresent();
        org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", null);
        var settings = new ScheduledRecaps.Settings("r", null, false, java.time.Instant.EPOCH);
        assertThatThrownBy(() -> flow.start(OWNER, 7, "manual", export, RecapQuota.MAX_BYTES + 1, settings))
                .isInstanceOf(AiVault.Unavailable.class);
        jdbc.update("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<500)
                INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen)
                SELECT i+?, 'free', 'job-'||i, 'export-'||i, 0, 0, 1, 'free', 100, 0, 0 FROM n
                """, OWNER);
        assertThatThrownBy(() -> flow.start(OWNER, 7, "manual", export, bytes(EXPORT).length, settings))
                .isInstanceOf(RecapQuota.QueueFull.class);
        assertThat(quota.queuedExport(OWNER, export)).isFalse();
    }

    @Test
    void queuedFreeWorkDoesNotChargePaidBalanceAfterFreeBalanceChanges() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        String export = register(EXPORT);
        var results = startSilent(export);
        jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 5, 1048575)));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("expired");
        assertThat(result.retryId()).isNull();
        assertThat(quota.free(OWNER).remaining()).isZero();
        assertThat(quota.pending()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void scheduledReservationDistinguishesDepletedBalanceFromDisabledPlan(boolean depleted) throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            if (depleted) jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
            else jdbc.update("UPDATE recap_plans SET enabled=0 WHERE id='free'");
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            throw new AssertionError("Reservation must fail before generation");
        }).when(luna).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo(depleted ? "tokens_exhausted" : "pass_limit");
        assertThat(result.retryId()).isNull();
        assertThat(quota.pending()).isEmpty();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void scheduledReservationRecognizesExhaustedRenewedPaidBuckets() throws Exception {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        jdbc.update("INSERT INTO recap_free VALUES(?,0,10,0)", OWNER);
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('old',42,100,5,1048575,unixepoch(),5,'charge',unixepoch()+500,'start')
                """);
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("old", 2000000000, 5,
                RecapQuota.MAX_BYTES, List.of(new RecapPasses.Bucket(2000000000, 5)))));
        String export = register(EXPORT);
        var results = startSilent(export);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            jdbc.update("UPDATE recap_orders SET remaining=0 WHERE id='old'");
            when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("new", 2000000000, 0,
                    RecapQuota.MAX_BYTES, List.of(new RecapPasses.Bucket(2000000000, 0)))));
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            throw new AssertionError("Reservation must fail before generation");
        }).when(luna).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("tokens_exhausted");
        assertThat(result.retryId()).isNull();
        assertThat(quota.pending()).isEmpty();
    }

    @Test
    void busyScheduledStartOffersRetryWithoutDisturbingQueuedWork() {
        var quota = serviceAccess();
        String other = register("Already queued");
        quota.enqueue(OWNER, quota.free(OWNER), other, "Other question", MODEL, false, false, 1, 0);
        String export = register(EXPORT);
        var result = startSilent(export).find(OWNER, "silent").orElseThrow();
        assertThat(result.status()).isEqualTo("failed");
        assertThat(result.errorCode()).isEqualTo("error_overload");
        assertThat(vault.recovery(OWNER, result.retryId()).orElseThrow().exportId()).isEqualTo(export);
        assertThat(quota.queuedExport(OWNER, other)).isTrue();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void fullScheduledQueueOffersRetryWithoutCharging() {
        var quota = serviceAccess();
        jdbc.update("""
                WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<500)
                INSERT INTO recap_jobs(owner,order_id,id,export_id,question,bonus,ceiling,plan_id,bytes,period,screen)
                SELECT i+?, 'free', 'job-'||i, 'export-'||i, 0, 0, 1, 'free', 100, 0, 0 FROM n
                """, OWNER);
        String export = register(EXPORT);
        var result = startSilent(export).find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("error_overload");
        assertThat(vault.recovery(OWNER, result.retryId()).orElseThrow().exportId()).isEqualTo(export);
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void rejectedScheduledWorkerReleasesQueueEntryBeforeRetry() {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        var deadlines = (java.util.concurrent.ScheduledExecutorService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "deadlines");
        deadlines.shutdown();
        flow.pumpRecaps();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("error_overload");
        assertThat(vault.recovery(OWNER, result.retryId()).orElseThrow().exportId()).isEqualTo(export);
        assertThat(quota.queued(OWNER)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
    }

    @Test
    void rejectedScheduledStartCanRetryWithItsPersonalProfile() {
        serviceAccess();
        vault.saveProfile(OWNER, "openai", bytes(FAKE), MODEL);
        var executor = (java.util.concurrent.ThreadPoolExecutor)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "requests");
        executor.shutdown();
        String export = register(EXPORT);
        var result = startSilent(export).find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("error_overload");
        assertThat(vault.recovery(OWNER, result.retryId()).orElseThrow().exportId()).isEqualTo(export);
        assertThat(flow.active(OWNER, export)).isFalse();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void oversizedScheduledStartDoesNotOfferAnIdenticalRetry() {
        var quota = serviceAccess();
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.of(new RecapPasses.Pass("paid", 2000000000, 2, 1)));
        jdbc.update("INSERT INTO recap_free(owner,quota,remaining,expires) VALUES(?,10,0,unixepoch()+100)", OWNER);
        var result = startSilent(register(EXPORT)).find(OWNER, "silent").orElseThrow();
        assertThat(result.errorCode()).isEqualTo("too_large");
        assertThat(result.retryId()).isNull();
        assertThat(quota.queued(OWNER)).isFalse();
    }

    @Test
    void scheduledServiceDeliveryHoldsUntilAckAndBlocksManualSend() throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        assertThat(flow.active(OWNER, export)).isTrue();
        assertThat(flow.active(OWNER, "other")).isFalse();
        assertThatThrownBy(() -> flow.start(OWNER, 7, "silent", export, 1, null))
                .isInstanceOf(AiVault.Unavailable.class);
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.status()).isEqualTo("ready");
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
        assertThat(vault.unsentAnswer(OWNER, result.deliveryId())).contains("Synthetic answer");
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        callback(OWNER, "ai:export:" + export);
        assertThat(vault.pendingDelivery(OWNER, export)).contains(result.deliveryId());
        assertThat(results.offered(OWNER, "silent", result.deliveryId())).isTrue();
        assertThat(quota.discardScheduledDelivery(OWNER, export, result.deliveryId())).isFalse();
        assertThat(quota.delivered(OWNER, export, result.deliveryId())).isTrue();
        assertThat(results.delivered(OWNER, "silent", result.deliveryId())).isTrue();
        assertThat(flow.active(OWNER, export)).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(9);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = AiProviders.Error.class, names = {"OVERLOAD", "TIMEOUT", "CONTEXT"})
    void scheduledProviderFailureRestoresBalanceAndOnlyTransientErrorsOfferRetry(AiProviders.Error error) throws Exception {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        var luna = (com.tcleaner.ai.OpenAiRecapService)
                org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        org.mockito.Mockito.doAnswer(call -> {
            call.getArgument(2, java.util.function.IntConsumer.class).accept(40000);
            assertThat(flow.active(OWNER, export)).isTrue();
            assertThat(flow.active(OWNER, "other")).isFalse();
            throw new AiProviders.Failure(error);
        }).when(luna).generateService(anyString(), anyString(), any());
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        var result = results.find(OWNER, "silent").orElseThrow();
        assertThat(result.status()).isEqualTo("failed");
        if (error == AiProviders.Error.CONTEXT) {
            assertThat(result.errorCode()).isEqualTo("too_large");
            assertThat(result.retryId()).isNull();
        } else {
            assertThat(vault.recovery(OWNER, result.retryId()).orElseThrow().exportId()).isEqualTo(export);
        }
        assertThat(results.retryByExport(OWNER, export, "late")).isFalse();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(flow.active(OWNER, export)).isFalse();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        verify(messenger, never()).sendAiStatusGetId(anyLong(), anyString(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void scheduledRecoveryOfInterruptedOrExpiredQueueIsSilent(boolean interrupted) {
        var quota = serviceAccess();
        String export = register(EXPORT);
        var results = startSilent(export);
        var entry = quota.pending().getFirst();
        if (interrupted) quota.reserve(entry, 500);
        else vault.forgetRecap(OWNER, entry.id());
        flow.pumpRecaps();
        assertThat(results.find(OWNER, "silent").orElseThrow().errorCode())
                .isEqualTo(interrupted ? "analysis_timeout" : "expired");
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        assertThat(flow.active(OWNER, export)).isFalse();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
    }

    @Test
    void subscriberCanUseBothIncludedFollowupsAfterLastFreeSummary() throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,1)", OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES,
                        List.of(new RecapPasses.Bucket(2000000000, 100)))));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        assertThat(quota.free(OWNER).remaining()).isZero();
        for (int i = 1; i <= 2; i++) {
            callback(OWNER, lastButton("ai:another:"));
            assertThat(flow.message(message(OWNER, "Question " + i))).isTrue();
            awaitAnalysisWorkers();
            assertThat(quota.pending().getFirst().bonus()).isTrue();
            flow.pumpRecaps();
            awaitAnalysisWorkers();
        }
        assertThat(quota.bonus(OWNER, export)).isFalse();
        callback(OWNER, lastButton("ai:another:"));
        assertThat(flow.message(message(OWNER, "Third question"))).isTrue();
        awaitAnalysisWorkers();
        assertThat(quota.pending()).isEmpty();
        assertThat(lastButton("ai:charge:")).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT SUM(delta) FROM recap_usage", Integer.class)).isEqualTo(-1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"renewal", "legacy", "exhausted", "expired"})
    void paidFollowupRechecksCurrentEntitlementAfterCounting(String change) throws Exception {
        var quota = serviceAccess();
        jdbc.update("INSERT INTO recap_free VALUES(?,unixepoch()+500,10,0)", OWNER);
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('sub',?,100,100,1048575,unixepoch(),100,'receipt',unixepoch()+3600,'start')
                """, OWNER);
        var passes = (RecapPasses) org.springframework.test.util.ReflectionTestUtils.getField(flow, "passes");
        var buckets = List.of(new RecapPasses.Bucket(2000000000, 100));
        when(passes.active(OWNER)).thenReturn(Optional.of(
                new RecapPasses.Pass("sub", 2000000000, 100, RecapQuota.MAX_BYTES, buckets)));
        String export = register(EXPORT);
        callback(OWNER, "ai:export:" + export);
        callback(OWNER, lastButton("ai:summary:"));
        callback(OWNER, lastButton("ai:charge:"));
        flow.pumpRecaps();
        awaitAnalysisWorkers();
        callback(OWNER, lastButton("ai:another:"));
        var luna = (com.tcleaner.ai.OpenAiRecapService) org.springframework.test.util.ReflectionTestUtils.getField(flow, "luna");
        when(luna.count(anyString(), anyString())).thenAnswer(call -> {
            var next = new RecapPasses.Pass("new", 2000000000, change.equals("exhausted") ? 0 : 100,
                    RecapQuota.MAX_BYTES, change.equals("legacy") ? List.of() : buckets);
            when(passes.active(OWNER)).thenReturn(change.equals("expired") ? Optional.empty() : Optional.of(next));
            return 100;
        });
        assertThat(flow.message(message(OWNER, "Follow up"))).isTrue();
        awaitAnalysisWorkers();
        assertThat(quota.queued(OWNER)).isEqualTo(change.equals("renewal"));
        assertThat(jdbc.queryForObject("SELECT remaining FROM recap_orders WHERE id='sub'", Integer.class)).isEqualTo(99);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"silent", "legacy", "manual"})
    void unreadableQueuedInstructionReleasesJobWithoutChargingOrDuplicatingAlerts(String mode) {
        var quota = serviceAccess();
        String export = register(EXPORT);
        ScheduledResultStore results = null;
        if ("manual".equals(mode)) {
            quota.enqueue(OWNER, quota.free(OWNER), export, "Summarize",
                    new AiProviders.Model("managed", RecapQuota.MAX_BYTES, null, null), false, false, 1, 0);
        } else {
            results = startSilent(export);
            if ("legacy".equals(mode)) {
                org.springframework.test.util.ReflectionTestUtils.setField(flow, "scheduledResults", null);
            }
        }
        var entry = quota.pending().getFirst();
        jdbc.update("UPDATE ai_recap_recovery SET instruction=zeroblob(length(instruction)) WHERE id=?", entry.id());
        flow.pumpRecaps();
        flow.pumpRecaps();
        assertThat(quota.pending()).isEmpty();
        assertThat(quota.free(OWNER).remaining()).isEqualTo(10);
        if ("silent".equals(mode)) {
            assertThat(results.find(OWNER, "silent").orElseThrow().errorCode()).isEqualTo("expired");
            verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        } else {
            verify(messenger).sendSensitive(eq(OWNER), anyString(), org.mockito.ArgumentMatchers.isNull());
        }
    }
}
