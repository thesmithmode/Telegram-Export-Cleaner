package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.invoices.SendInvoice;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BotStarsTest {
    private final TelegramClient client = mock(TelegramClient.class);
    private BotMessenger messenger;
    private final BotUserUpserter users = mock(BotUserUpserter.class);
    private final BotSecurityGate gate = mock(BotSecurityGate.class);
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());
    private final ObjectMapper json = new ObjectMapper();
    private RecapPasses passes;
    private BotStars stars;
    private org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    void navigationReturnsToTheActualPageAndTruncatesRevisitedPaths() {
        stars.visit(42, 7, "ai:pass");
        stars.visit(42, 7, "ai:plans");
        stars.visit(42, 7, "ai:sub:manage");
        stars.visit(42, 7, "billing:support");
        assertThat(stars.backAction(42, 7, "fallback")).isEqualTo("ai:sub:manage");
        stars.visit(42, 7, "ai:plans");
        assertThat(stars.backAction(42, 7, "fallback")).isEqualTo("ai:pass");
        stars.visit(42, 7, "billing:terms");
        assertThat(stars.backAction(42, 7, "fallback")).isEqualTo("ai:plans");
        assertThat(stars.backAction(43, 7, "fallback")).isEqualTo("fallback");
        assertThat(stars.backAction(42, 8, "fallback")).isEqualTo("fallback");
    }

    @Test
    void navigationIgnoresMutationsAndCopiesOnlyToValidReplacementCards() {
        stars.visit(42, 0, "ai:plans");
        stars.visit(42, 7, "ai:pass");
        stars.visit(42, 7, "ai:plan:upgrade:gold");
        assertThat(stars.backAction(42, 7, "fallback")).isEqualTo("fallback");
        stars.visit(42, 7, "billing:terms");
        stars.copyNavigation(42, 7, 0);
        stars.copyNavigation(42, 99, 8);
        assertThat(stars.backAction(42, 8, "fallback")).isEqualTo("fallback");
        stars.copyNavigation(42, 7, 8);
        stars.resetNavigation(42, 7);
        assertThat(stars.backAction(42, 7, "fallback")).isEqualTo("fallback");
        assertThat(stars.backAction(42, 8, "fallback")).isEqualTo("ai:pass");
    }

    @Test
    void standaloneTermsAndSupportReturnToTheirOwnSources() {
        when(messenger.sendAiStatusGetId(eq(42L), anyString(), any())).thenReturn(17);
        assertThat(stars.support(42, "/terms")).isTrue();
        assertThat(stars.support(42, "/paysupport", 17)).isTrue();
        var cards = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(17), anyString(), cards.capture());
        assertThat(cards.getValue().getKeyboard().getLast().getFirst().getCallbackData())
                .isEqualTo("billing:terms");
        stars.visit(42, 17, "billing:terms");
        assertThat(stars.backAction(42, 17, "fallback")).isEqualTo("billing:back");
        assertThat(stars.support(42, "/paysupport")).isTrue();
        verify(messenger).sendSensitive(eq(42L), anyString(), cards.capture());
        assertThat(cards.getValue().getKeyboard().getLast().getFirst().getCallbackData()).isEqualTo("billing:back");
    }

    @Test
    void editingAnExistingCardTransfersHistoryToTheReplacement() {
        when(messenger.editMessage(eq(42L), eq(7), anyString(), any())).thenReturn(8);
        stars.visit(42, 7, "ai:pass");
        assertThat(stars.support(42, "/terms", 7)).isTrue();
        assertThat(stars.backAction(42, 8, "fallback")).isEqualTo("ai:pass");
    }

    // Capture menus separately, but let invoices and pre-checkout exercise the real delivery policy.
    static BotMessenger messengerWithInteractiveApi(TelegramClient client) throws TelegramApiException {
        var messenger = mock(BotMessenger.class);
        var delivery = new BotMessenger(client, "synthetic");
        doAnswer(call -> delivery.executeInteractive(call.getArgument(0), call.getArgument(1)))
                .when(messenger).executeInteractive(any(), any());
        return messenger;
    }

    @BeforeEach
    void init(@TempDir Path temp) throws Exception {
        db = RecapPassesTest.database(temp);
        var providers = mock(AiProviders.class);
        var adapter = mock(AiProviders.Adapter.class);
        when(adapter.id()).thenReturn("openai");
        when(providers.get("openai")).thenReturn(adapter);
        passes = new RecapPasses(db, RecapPassesTest.vault(db), providers, json, RecapPassesTest.CONFIG, "", true, 999L);
        when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.EN);
        messenger = messengerWithInteractiveApi(client);
        stars = new BotStars(client, passes, i18n, users, messenger, gate);
    }

    private Update checkout(long user, String id) throws Exception {
        return json.readValue("""
                {"update_id":11,"pre_checkout_query":{"id":"query","from":{"id":%d,"is_bot":false,"first_name":"Buyer"},
                 "currency":"XTR","total_amount":25,"invoice_payload":"%s"}}
                """.formatted(user, id), Update.class);
    }

    private Update receipt(long user, String type, String id, boolean refund) throws Exception {
        return json.readValue("""
                {"update_id":12,"message":{"message_id":111,"date":1767211200,
                 "chat":{"id":%d,"type":"%s"},"%s":{"currency":"XTR","total_amount":25,
                 "invoice_payload":"%s","telegram_payment_charge_id":"charge","provider_payment_charge_id":""}}}
                """.formatted(user, type, refund ? "refunded_payment" : "successful_payment", id), Update.class);
    }


    @Test void settlementFailureReportsOnlyWhenAlertsConfigured() throws Exception {
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "q", "XTR", 25)).isTrue();
        db.execute("DROP TABLE recap_orders");
        var receipt = receipt(42, "private", id, false);
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> stars.handle(receipt));
        var alerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(stars, "ownerAlerts", alerts);
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> stars.handle(receipt));
        verify(alerts).failed(42, OwnerAlerts.Fault.PAYMENT);
    }
    @Test void reviewReportsPaymentForReconciliation() throws Exception {
        var mocked = mock(RecapPasses.class);
        var instance = new BotStars(client, mocked, i18n, users, messenger, gate);
        var alerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(instance, "ownerAlerts", alerts);
        when(mocked.settle(anyLong(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt(), anyString(), any(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(RecapPasses.Settlement.REVIEW);
        assertThat(instance.handle(receipt(42, "private", "rs.review", false))).isTrue();
        verify(alerts).failed(42, OwnerAlerts.Fault.PAYMENT);
        verify(alerts, never()).paid(anyLong(), anyString());
        verify(messenger).sendSensitive(eq(42L), anyString(), isNull());
    }

    @Test
    void delayedSecondPaymentShowsTheEndOfPrepaidAccess() throws Exception {
        String delayed = passes.order(42);
        assertThat(passes.approve(42, delayed, "first", "XTR", 25)).isTrue();
        db.update("UPDATE recap_orders SET reserved_until=0");
        String current = passes.order(42);
        assertThat(passes.approve(42, current, "second", "XTR", 25)).isTrue();
        assertThat(passes.record(42, current, "XTR", 25, "current-charge", false)).isTrue();
        assertThat(stars.handle(receipt(42, "private", delayed, false))).isTrue();
        long end = passes.active(42).orElseThrow().expires() + 2592000;
        String until = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochSecond(end));
        verify(messenger).sendSensitive(42, i18n.msg(BotLanguage.EN, "bot.ai.pass_queued", until), null);
    }

    @Test
    void repeatedPaymentButtonDoesNotFloodTheChatWithInvoices() throws Exception {
        for (int i=0; i<10; i++) stars.invoice(42);
        stars.invoice(43);
        verify(messenger, times(2)).executeInteractive(any(
                org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod.class), any(java.time.Duration.class));
        var issued = ArgumentCaptor.forClass(SendInvoice.class);
        verify(client, times(2)).execute(issued.capture());
        assertThat(issued.getAllValues()).extracting(SendInvoice::getChatId).containsExactly("42", "43");
    }

    @Test
    void settingsOfferOnlyWhenTheDeploymentEnablesSales() {
        var keyboard = new BotKeyboards(i18n);
        org.springframework.test.util.ReflectionTestUtils.setField(keyboard, "passes", passes);
        assertThat(keyboard.settingsKeyboard(BotLanguage.RU, true).getKeyboard().stream()
                .flatMap(java.util.Collection::stream).map(b -> b.getCallbackData())).contains("ai:pass");
        org.springframework.test.util.ReflectionTestUtils.setField(keyboard, "passes",
                new RecapPasses(null, null, null, json, ""));
        assertThat(keyboard.settingsKeyboard(BotLanguage.RU, true).getKeyboard().stream()
                .flatMap(java.util.Collection::stream).map(b -> b.getCallbackData())).doesNotContain("ai:pass");
    }

    @Test
    void invoiceAndPreCheckoutNeverGrantAccessWithoutASettledReceipt() throws Exception {
        stars.invoice(42);
        var captured = ArgumentCaptor.forClass(SendInvoice.class);
        verify(client).execute(captured.capture());
        var invoice = captured.getValue();
        assertThat(invoice.getCurrency()).isEqualTo("XTR");
        assertThat(invoice.getProviderToken()).isEmpty();
        assertThat(invoice.getChatId()).isEqualTo("42");
        assertThat(invoice.getPrices()).singleElement().satisfies(price ->
                assertThat(price.getAmount()).isEqualTo(25));
        assertThat(invoice.getDescription()).contains("30", "1 KB");
        String id = invoice.getPayload();
        assertThat(id).doesNotContain("sk-").hasSizeBetween(1, 128);
        assertThat(stars.handle(checkout(42, id))).isTrue();
        var answer = ArgumentCaptor.forClass(AnswerPreCheckoutQuery.class);
        verify(client).execute(answer.capture());
        assertThat(json.valueToTree(answer.getValue()).path("ok").asBoolean()).isTrue();
        var methods = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod.class);
        var budgets = ArgumentCaptor.forClass(java.time.Duration.class);
        verify(messenger, times(2)).executeInteractive(methods.capture(), budgets.capture());
        assertThat(methods.getAllValues()).anySatisfy(method -> assertThat(method).isInstanceOf(AnswerPreCheckoutQuery.class));
        assertThat(budgets.getAllValues()).anySatisfy(budget ->
                assertThat(budget).isPositive().isLessThanOrEqualTo(java.time.Duration.ofSeconds(10)));
        assertThat(passes.active(42)).isEmpty();

        when(gate.isBlocked(42)).thenReturn(true);
        assertThat(stars.handle(receipt(43, "private", id, false))).isTrue();
        assertThat(stars.handle(receipt(42, "group", id, false))).isTrue();
        var noChat = receipt(42, "private", id, false);
        noChat.getMessage().setChat(null);
        assertThat(stars.handle(noChat)).isTrue();
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        var alerts = org.mockito.Mockito.mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(stars, "ownerAlerts", alerts);
        var payment = receipt(42, "private", id, false);
        assertThat(stars.handle(payment)).isTrue();
        assertThat(stars.handle(payment)).isTrue();
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo(id);
        verify(messenger).sendSensitive(42, i18n.msg(BotLanguage.EN, "bot.ai.pass_paid"), null);
        var refund = receipt(42, "private", id, true);
        assertThat(stars.handle(refund)).isTrue();
        assertThat(stars.handle(refund)).isTrue();
        assertThat(stars.handle(payment)).isTrue();
        assertThat(passes.active(42)).isEmpty();
        verify(messenger).sendSensitive(42, i18n.msg(BotLanguage.EN, "bot.ai.pass_refund"), null);
        verify(alerts).paid(42, "charge");
        verify(messenger, times(2)).sendSensitive(eq(42L), anyString(), isNull());
    }

    @Test
    void invalidOwnerAndBlockedBuyerBothReceiveExplicitRejection() throws Exception {
        String id = passes.order(42);
        when(gate.isBlocked(42)).thenReturn(true);
        assertThat(stars.handle(checkout(42, id))).isTrue();
        assertThat(stars.handle(checkout(43, id))).isTrue();
        var captured = ArgumentCaptor.forClass(AnswerPreCheckoutQuery.class);
        verify(client, times(2)).execute(captured.capture());
        for (var answer : captured.getAllValues()) {
            assertThat(json.valueToTree(answer).path("ok").asBoolean(true)).isFalse();
            assertThat(answer.getErrorMessage()).isEqualTo(i18n.msg(BotLanguage.EN, "bot.ai.pass_rejected"));
        }
        var methods = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod.class);
        verify(messenger, times(2)).executeInteractive(methods.capture(), any(java.time.Duration.class));
        assertThat(methods.getAllValues()).allSatisfy(method -> assertThat(method).isInstanceOf(AnswerPreCheckoutQuery.class));
        assertThat(passes.record(42, id, "XTR", 25, "receipt", false)).isFalse();
    }

    @Test
    void transportFailuresDoNotActivatePurchasesAndOrdinaryUpdatesPassThrough() throws Exception {
        when(client.execute(any(SendInvoice.class))).thenThrow(new TelegramApiException("offline"));
        stars.invoice(42);
        verify(messenger).sendSensitive(42, i18n.msg(BotLanguage.EN, "bot.ai.unavailable"), null);
        when(client.execute(any(AnswerPreCheckoutQuery.class))).thenThrow(new TelegramApiException("timeout"));
        assertThat(stars.handle(checkout(42, passes.order(42)))).isTrue();
        assertThat(passes.active(42)).isEmpty();
        assertThat(stars.handle(json.readValue("{}", Update.class))).isFalse();
        assertThat(stars.handle(json.readValue("{\"message\":{\"text\":\"hello\"}}", Update.class))).isFalse();
        assertThat(stars.support(42, "/start")).isFalse();
        var disabled = new RecapPasses(null, null, null, json, "");
        assertThat(new BotStars(client, disabled, i18n, users, messenger, gate).support(42, "/terms")).isTrue();
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void localizedTermsAndAcceptanceInterpolateEveryValue(BotLanguage language) {
        when(users.resolveLanguage(42)).thenReturn(language);
        assertThat(stars.support(42, "/paysupport")).isTrue();
        assertThat(stars.support(42, "/terms")).isTrue();
        var text = ArgumentCaptor.forClass(String.class);
        verify(messenger).sendSensitive(eq(42L), text.capture(), any());
        verify(messenger).sendAiStatusGetId(eq(42L), text.capture(), any());
        assertThat(text.getValue()).startsWith(i18n.msg(language, "bot.ai.pass_offer", passes.price,
                passes.quota, passes.kb, passes.providerNames(), "/terms", "/paysupport"))
                .contains("/paysupport", passes.providerNames()).hasSizeLessThanOrEqualTo(4096);
        assertThat(i18n.msg(language, "bot.ai.sub_schedules", 20))
                .contains(java.text.NumberFormat.getIntegerInstance(language.getLocale()).format(20)).doesNotContain("{", "bot.ai.");
        String subscription = i18n.msg(language, "bot.ai.subscription_terms") + "\n\n"
                + i18n.msg(language, "bot.ai.service_conditions");
        assertThat(subscription).startsWith("📄 ").contains("/paysupport").doesNotContain("@", "bot.ai.", "{")
                .hasSizeLessThanOrEqualTo(4096);
        assertThat(text.getAllValues()).allSatisfy(line ->
                assertThat(line).doesNotContain(passes.support, passes.terms, "{", "bot.ai."));
        String offer = i18n.msg(language, "bot.ai.pass_offer", "25", "40", "512", "route1",
                passes.terms, passes.support);
        assertThat(offer).contains("25", "40", "512", "route1", passes.terms, passes.support)
                .doesNotContain("{", "bot.ai.");
        assertThat(i18n.msg(language, "bot.ai.pass_accept", "25")).contains("25").doesNotContain("{");
        assertThat(i18n.msg(language, "bot.ai.pass_active", "date1", "99", passes.support))
                .contains("date1", "99", passes.support).doesNotContain("{");
        assertThat(i18n.msg(language, "bot.ai.pass_route", "99", "route1"))
                .contains("99", "route1").doesNotContain("{");
        assertThat(i18n.msg(language, "bot.ai.pass_invoice", "100", "128"))
                .contains("30", "100", "128").hasSizeBetween(1, 255).doesNotContain("{", "bot.ai.");
        assertThat(i18n.msg(language, "bot.ai.pass_queued", "date1")).contains("date1").doesNotContain("{", "bot.ai.");
        assertThat(i18n.msg(language, "bot.ai.pass_title")).hasSizeBetween(1, 32).doesNotContain("bot.ai.");
    }

    @Test
    void staleRecurringButtonsCannotIssueInvoicesInLegacyMode() {
        var legacy = new BotStars(client, passes, i18n, users, messenger, gate, new RecapSubscriptions(db));
        for (String action : java.util.List.of("ai:plans", "ai:plan:start", "ai:sub:resume")) {
            assertThat(stars.subscription(42, action)).isFalse();
            assertThat(legacy.subscription(42, action)).isFalse();
        }
        org.mockito.Mockito.verifyNoInteractions(client, messenger);
    }

    @Test
    void scheduledRefundRespectsLongTelegramCooldown() throws Exception {
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout", "XTR", 25)).isTrue();
        assertThat(passes.record(42, id, "XTR", 25, "charge", false)).isTrue();
        db.update("""
                INSERT INTO recap_refund_approvals(charge,owner,price,payload,kind,actor)
                SELECT charge,owner,price,payload,kind,'owner' FROM recap_refundable WHERE charge='charge'
                """);
        var method = org.telegram.telegrambots.meta.api.methods.payments.RefundStarPayment.class;
        var rejected = rateLimited(3600);
        when(client.execute(any(method))).thenThrow(rejected);
        stars.refundApprovedPayments();
        stars.refundApprovedPayments();
        verify(client).execute(any(method));
        assertThat(db.queryForObject("SELECT retry_after-unixepoch() FROM recap_refund_approvals WHERE charge='charge'",
                Long.class)).isBetween(3590L, 3600L);
        verify(messenger).awaitBotApiSlot(null);
        assertThat(passes.active(42)).isPresent();
    }

    @Test
    void scheduledCancellationKeepsTheLongerOfLocalAndTelegramDelays() throws Exception {
        var bot = new BotStars(client, passes, i18n, users, messenger, gate, new RecapSubscriptions(db));
        db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,first_charge,cancel_retry_at)
                VALUES ('a',42,'basic',25,1,1,'slow',0),('b',43,'basic',25,1,1,'fast',0)
                """);
        var method = org.telegram.telegrambots.meta.api.methods.payments.star.EditUserStarSubscription.class;
        var slow = rateLimited(300);
        var fast = rateLimited(2);
        when(client.execute(any(method))).thenAnswer(call -> {
            throw call.getArgument(0, method).getUserId() == 42L ? slow : fast;
        });
        bot.cancelUpgradedRenewals();
        bot.cancelUpgradedRenewals();
        verify(client, times(2)).execute(any(method));
        var delays = db.queryForList("SELECT cancel_retry_at-unixepoch() FROM recap_checkouts ORDER BY payload", Long.class);
        assertThat(delays.getFirst()).isBetween(290L, 300L);
        assertThat(delays.getLast()).isBetween(50L, 60L);
        verify(messenger, times(2)).awaitBotApiSlot(null);
    }

    @Test
    void cancellationWithoutConfirmationKeepsTheLocalRetryDeadline() throws Exception {
        var bot = new BotStars(client, passes, i18n, users, messenger, gate, new RecapSubscriptions(db));
        db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,first_charge,cancel_retry_at)
                VALUES ('a',42,'basic',25,1,1,'no-parameters',0),('b',43,'basic',25,1,1,'no-delay',0),
                       ('c',44,'basic',25,1,1,'zero',0),('d',45,'basic',25,1,1,'rejected',0)
                """);
        var missing = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        when(missing.getErrorCode()).thenReturn(429);
        var noDelay = rateLimited(null);
        var zero = rateLimited(0);
        var method = org.telegram.telegrambots.meta.api.methods.payments.star.EditUserStarSubscription.class;
        when(client.execute(any(method))).thenThrow(missing, noDelay, zero).thenReturn(false);
        bot.cancelUpgradedRenewals();
        bot.cancelUpgradedRenewals();
        verify(client, times(4)).execute(any(method));
        assertThat(db.queryForList("SELECT cancel_retry_at-unixepoch() FROM recap_checkouts", Long.class))
                .hasSize(4).allSatisfy(delay -> assertThat(delay).isBetween(50L, 60L));
    }

    private static TelegramApiException rateLimited(Integer seconds) {
        var rejected = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(rejected.getErrorCode()).thenReturn(429);
        when(rejected.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(seconds);
        return rejected;
    }

    @Test
    void subscriptionMenusRespectBalanceAndRenewalWindows() {
        var billing = mock(RecapPasses.class);
        var subscriptions = mock(RecapSubscriptions.class);
        var bot = new BotStars(client, billing, i18n, users, messenger, gate, subscriptions);
        var basic = new RecapSubscriptions.Plan("basic", 25, 10, 1);
        var pro = new RecapSubscriptions.Plan("pro", 50, 20, 1);
        var state = new RecapSubscriptions.State("basic", "charge", 4102444800L, false, null, false, 25, 1);
        when(billing.recurringEnabled()).thenReturn(true);
        when(subscriptions.plans(42L)).thenReturn(java.util.List.of(basic, pro));
        when(subscriptions.state(42)).thenReturn(state);
        when(subscriptions.balance(42)).thenReturn(new RecapSubscriptions.Balance(5, 10, state.expires(), false, false, java.util.List.of()));
        assertThat(bot.hasUpgrade(42)).isTrue();
        assertThat(bot.subscription(42, "ai:plans", 7)).isTrue();
        assertThat(bot.subscription(42, "ai:upgrades", 7)).isTrue();
        when(subscriptions.balance(42)).thenReturn(new RecapSubscriptions.Balance(0, 10, state.expires(), true, false, java.util.List.of()));
        assertThat(bot.hasUpgrade(42)).isTrue();
        assertThat(bot.subscription(42, "ai:plans", 7)).isTrue();
        when(subscriptions.balance(42)).thenReturn(new RecapSubscriptions.Balance(5, 10, state.expires(), false, true, java.util.List.of()));
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(bot.subscription(42, "ai:upgrades", 7)).isTrue();
        when(subscriptions.state(42)).thenReturn(new RecapSubscriptions.State("basic", "charge", 1, false, null, false, 25, 1));
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(bot.subscription(42, "ai:upgrades", 7)).isTrue();
        when(subscriptions.state(42)).thenReturn(null);
        when(subscriptions.exhaustedAfterRefund(42)).thenReturn(true);
        assertThat(bot.hasUpgrade(42)).isTrue();
        assertThat(bot.subscription(42, "ai:upgrades", 7)).isTrue();
        when(subscriptions.plans(42L)).thenReturn(java.util.List.of());
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(bot.subscription(42, "ai:plans", 7)).isTrue();
    }

    @Test
    void staleSubscriptionActionsCannotMutateOrCharge() {
        var billing = mock(RecapPasses.class);
        var subscriptions = mock(RecapSubscriptions.class);
        var bot = new BotStars(client, billing, i18n, users, messenger, gate, subscriptions);
        when(billing.recurringEnabled()).thenReturn(true);
        when(billing.recurringSalesOpen()).thenReturn(true);
        var state = new RecapSubscriptions.State("basic", "charge", 4102444800L, false, null, false, 25, 1);
        when(subscriptions.state(42)).thenReturn(state);
        for (String action : java.util.List.of("ai:sub:cancel:stale", "ai:sub:resume:stale", "ai:plan:downgrade:confirm:stale",
                "ai:plan:upgrade:confirm:stale", "ai:plan:replace:stale", "ai:plan:downgrade:missing", "ai:plan:upgrade:missing", "ai:plan:missing")) {
            assertThat(bot.subscription(42, action, 7)).isTrue();
        }
        org.mockito.Mockito.verifyNoInteractions(client);
        verify(subscriptions, never()).setCancelled(anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void downgradeRequiresMatchingConfirmationAndClearsPendingOnTelegramFailure() throws Exception {
        var billing = mock(RecapPasses.class);
        var subscriptions = mock(RecapSubscriptions.class);
        var bot = new BotStars(client, billing, i18n, users, messenger, gate, subscriptions);
        var state = new RecapSubscriptions.State("pro", "charge", 4102444800L, false, null, false, 50, 1);
        var basic = new RecapSubscriptions.Plan("basic", 25, 10, 2);
        when(billing.recurringEnabled()).thenReturn(true);
        when(billing.recurringSalesOpen()).thenReturn(true);
        when(subscriptions.state(42)).thenReturn(state);
        when(subscriptions.plan(42L, "basic")).thenReturn(basic);
        when(subscriptions.plans(42L)).thenReturn(java.util.List.of(basic));
        when(subscriptions.scheduleDowngrade(42, state, "basic", 2)).thenReturn(true);
        assertThat(bot.subscription(42, "ai:plan:downgrade:basic", 7)).isTrue();
        var cards = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(7), anyString(), cards.capture());
        String confirmation = cards.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        when(client.execute(any(org.telegram.telegrambots.meta.api.methods.payments.star.EditUserStarSubscription.class)))
                .thenThrow(new TelegramApiException("unavailable"));
        assertThat(bot.subscription(42, confirmation, 7)).isTrue();
        verify(subscriptions).clearPending(42, "charge", "basic");
        verify(subscriptions, never()).setCancelled(anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(messenger).awaitBotApiSlot(null);
    }

    @Test
    void upgradeConfirmationExpiresWhenRenewalApproaches() throws Exception {
        var billing = mock(RecapPasses.class);
        var subscriptions = mock(RecapSubscriptions.class);
        var bot = new BotStars(client, billing, i18n, users, messenger, gate, subscriptions);
        var state = new RecapSubscriptions.State("basic", "charge", 4102444800L, false, null, false, 25, 1);
        var pro = new RecapSubscriptions.Plan("pro", 50, 20, 1);
        when(billing.recurringEnabled()).thenReturn(true);
        when(billing.recurringSalesOpen()).thenReturn(true);
        when(subscriptions.state(42)).thenReturn(state);
        when(subscriptions.plan(42L, "pro")).thenReturn(pro);
        when(subscriptions.plans(42L)).thenReturn(java.util.List.of(pro));
        when(subscriptions.previewUpgrade(42, state, pro)).thenReturn(new RecapSubscriptions.Estimate(50, 20));
        assertThat(bot.subscription(42, "ai:plan:upgrade:pro", 7)).isTrue();
        var cards = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(7), anyString(), cards.capture());
        String confirmation = cards.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        when(client.execute(any(org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink.class))).thenReturn("https://t.me/invoice");
        when(subscriptions.upgrade(42, pro, state)).thenReturn("payload");
        assertThat(bot.subscription(42, confirmation, 7)).isTrue();
        verify(subscriptions).upgrade(42, pro, state);
        verify(messenger).executeInteractive(any(
                org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod.class), any(java.time.Duration.class));
        when(subscriptions.state(42)).thenReturn(new RecapSubscriptions.State("basic", "charge", 1, false, null, false, 25, 1));
        assertThat(bot.subscription(42, "ai:plan:upgrade:pro", 7)).isTrue();
        verify(subscriptions, times(1)).upgrade(42, pro, state);
    }

    @Test
    void paymentAlertsOnlyForNewPrivateSettlements() throws Exception {
        var alerts = mock(OwnerAlerts.class);
        org.springframework.test.util.ReflectionTestUtils.setField(stars, "ownerAlerts", alerts);
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout", "XTR", 25)).isTrue();
        var update = receipt(42, "private", id, false);
        assertThat(stars.handle(update)).isTrue();
        assertThat(stars.handle(update)).isTrue();
        assertThat(stars.handle(receipt(42, "group", id, false))).isTrue();
        assertThat(stars.handle(receipt(42, "private", id, true))).isTrue();
        verify(alerts, times(1)).paid(42, "charge");
        verify(alerts, never()).failed(anyLong(), any());
    }

    @Test
    void legacyRefundNeedsApprovalAndIsSentOnlyOnce() throws Exception {
        String id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout", "XTR", 25)).isTrue();
        assertThat(passes.record(42, id, "XTR", 25, "legacy-charge", false)).isTrue();
        var request = org.telegram.telegrambots.meta.api.methods.payments.RefundStarPayment.class;
        stars.refundApprovedPayments();
        verify(client, never()).execute(any(request));
        assertThat(db.update("""
                INSERT INTO recap_refund_approvals(charge,owner,price,payload,kind,actor)
                SELECT charge,owner,price,payload,kind,'owner' FROM recap_refundable WHERE charge='legacy-charge'
                """)).isOne();
        when(client.execute(any(request))).thenReturn(true);
        stars.refundApprovedPayments();
        stars.refundApprovedPayments();
        var captured = ArgumentCaptor.forClass(request);
        verify(client).execute(captured.capture());
        assertThat(captured.getValue().getUserId()).isEqualTo(42L);
        assertThat(captured.getValue().getTelegramPaymentChargeId()).isEqualTo("legacy-charge");
        assertThat(passes.active(42)).isEmpty();
        verify(messenger).sendSensitive(42, i18n.msg(BotLanguage.EN, "bot.ai.pass_refund"), null);
    }

    @Test
    void supportReturnsToThePassOrSettingsWhenSubscriptionsAreUnavailable() {
        assertThat(stars.support(42, "/terms", 7)).isTrue();
        var disabled = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class), json, "", "", false, 0);
        var offline = new BotStars(client, disabled, i18n, users, messenger, gate);
        assertThat(offline.support(42, "/terms", 7)).isTrue();
        var cards = ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger, times(2)).editMessage(eq(42L), eq(7), anyString(), cards.capture());
        assertThat(cards.getAllValues()).extracting(card -> card.getKeyboard().getLast().getFirst().getCallbackData())
                .containsExactly("ai:pass", BotKeyboards.SETTINGS_BACK);
    }

    @Test
    void unavailablePlansExplainTheProblemOnAnExistingCard() {
        assertThat(stars.subscription(42, "ai:plans", 7)).isTrue();
        verify(messenger).editMessage(eq(42L), eq(7), eq(i18n.msg(BotLanguage.EN, "bot.ai.sales_paused")), any());
    }
}
