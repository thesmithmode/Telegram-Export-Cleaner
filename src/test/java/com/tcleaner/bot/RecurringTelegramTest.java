package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiVault;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.methods.payments.RefundStarPayment;
import org.telegram.telegrambots.meta.api.methods.payments.star.EditUserStarSubscription;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RecurringTelegramTest {
    private final ObjectMapper json = new ObjectMapper();
    private final TelegramClient client = mock(TelegramClient.class);
    private RecapPasses passes;
    private BotStars bot;
    private JdbcTemplate db;
    private RecapSubscriptions subscriptions;
    private BotMessenger messenger;
    private BotSecurityGate gate;

    @BeforeEach
    void init(@TempDir Path temp) throws Exception {
        db = RecapPassesTest.database(temp);
        // Historical tariff fixture exercises legacy pro contracts and their upgrades.
        db.update("UPDATE recap_plans SET price=300,quota=320,revision=1 WHERE id='plus'");
        db.update("UPDATE recap_plans SET price=1000,quota=1100,enabled=1,revision=1 WHERE id='pro'");
        db.update("UPDATE recap_plans SET price=5000,quota=5500,revision=1 WHERE id='max'");
        passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class), json, "",
                "fixture", true, 999L);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42)).thenReturn(BotLanguage.RU);
        subscriptions = new RecapSubscriptions(db);
        messenger = BotStarsTest.messengerWithInteractiveApi(client);
        gate = mock(BotSecurityGate.class);
        bot = new BotStars(client, passes, new BotI18n(new BotI18nConfig().botMessageSource()), users,
                messenger, gate, subscriptions);
        doReturn("https://t.me/$fixture").when(client).execute(any(CreateInvoiceLink.class));
    }

    private Update payment(String payload, String charge, boolean first, int end) throws Exception {
        return json.readValue("""
                {"update_id":100,"message":{"message_id":111,"date":1767211200,
                 "chat":{"id":42,"type":"private"},"successful_payment":{"currency":"XTR","total_amount":100,
                 "invoice_payload":"%s","telegram_payment_charge_id":"%s","provider_payment_charge_id":"",
                 "is_recurring":true,"is_first_recurring":%s,"subscription_expiration_date":%d}}}
                """.formatted(payload, charge, first, end), Update.class);
    }

    private Update checkout(String payload, int amount) throws Exception {
        return json.readValue("""
                {"update_id":101,"pre_checkout_query":{"id":"checkout","from":{"id":42,"is_bot":false,"first_name":"Buyer"},
                 "currency":"XTR","total_amount":%d,"invoice_payload":"%s"}}
                """.formatted(amount,payload),Update.class);
    }

    private Update refund(String payload,String charge,int amount) throws Exception {
        return json.readValue("""
                {"update_id":102,"message":{"message_id":112,"date":1767211200,
                 "chat":{"id":42,"type":"private"},"refunded_payment":{"currency":"XTR","total_amount":%d,
                 "invoice_payload":"%s","telegram_payment_charge_id":"%s","provider_payment_charge_id":""}}}
                """.formatted(amount,payload,charge),Update.class);
    }

    private InlineKeyboardButton renderedButton(String caption) {
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, atLeastOnce()).trySendWithKeyboardOutcome(eq(42L), anyString(), markup.capture());
        return markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .filter(button -> button.getText().contains(caption)).findFirst().orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void currentSubscriberStillSeesPurchasedBalanceWhenNoPlansAreForSale(boolean paused) throws Exception {
        activate();
        db.update("UPDATE recap_orders SET remaining=37 WHERE charge='initial'");
        if (paused) db.update("UPDATE recap_sales SET paused=1");
        else db.update("UPDATE recap_plans SET enabled=0 WHERE price>0");
        var old = subscriptions.state(42);
        assertThat(subscriptions.plans(42L)).isEmpty();
        assertThat(bot.subscription(42, "ai:plans", 99)).isTrue();
        var heading = ArgumentCaptor.forClass(String.class);
        var keys = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L),eq(99),heading.capture(),keys.capture());
        assertThat(heading.getValue()).contains("Start", "Действует до", "37 из 100", "покупки")
                .doesNotContain("скоро появятся");
        assertThat(keys.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData))
                .contains(BotStars.renewalAction(old, true), "billing:terms", "billing:support")
                .noneMatch(action -> action.startsWith("ai:plan:"));
        assertThat(subscriptions.state(42)).isEqualTo(old);
        verify(client, never()).execute(any(CreateInvoiceLink.class));
    }

    @Test
    void pausedSalesExplainOldPlanButtonsAndKeepManagementAvailable() throws Exception {
        activate();
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(bot.subscription(42, "ai:plans")).isTrue();
        assertThat(renderedButton("Отключить автопродление").getCallbackData()).startsWith("ai:sub:cancel:");
        assertThat(subscriptions.plans()).isEmpty();
        org.mockito.Mockito.clearInvocations(client, messenger);
        assertThat(bot.subscription(42, "ai:plan:upgrade:plus", 99)).isTrue();
        verify(messenger).editMessage(eq(42L), eq(99), contains("скоро появятся"), any());
        verify(client, never()).execute(any(CreateInvoiceLink.class));
    }

    @Test
    void planSelectionTermsAndSupportReuseTheLockedExportCard() {
        var sessions = new BotSessionRegistry();
        var session = sessions.get(42);
        session.setState(UserSession.State.AWAITING_DATE_CHOICE);
        session.rememberPanel(99);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "sessions", sessions);
        assertThat(bot.subscription(42, "ai:plans", 99)).isTrue();
        assertThat(bot.support(42, "/terms", 99)).isTrue();
        assertThat(bot.support(42, "/paysupport", 99)).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, times(3)).editMessage(eq(42L), eq(99), anyString(), markup.capture());
        assertThat(markup.getAllValues()).extracting(k -> k.getKeyboard().getLast().getFirst().getCallbackData())
                .containsExactly(session.bind(ExportBot.CB_BACK_TO_DATE_CHOICE), "ai:plans", "billing:terms");
        org.mockito.Mockito.clearInvocations(messenger);
        assertThat(bot.subscription(42, "ai:plan:start", 99)).isTrue();
        verify(messenger).editMessage(eq(42L), eq(99), contains("100 токенов на 30 дней"), any());
        verify(messenger, never()).sendSensitive(anyLong(), anyString(), any());
        verify(messenger, never()).trySendWithKeyboardOutcome(anyLong(), anyString(), any());
    }

    @Test
    void refundedRefreshAllowsAnotherPurchaseAfterCancellation() {
        var plan = subscriptions.plan("start");
        int now = (int) java.time.Instant.now().getEpochSecond();
        String first = subscriptions.checkout(42, plan);
        assertThat(passes.approveSubscription(42, first, "a", "XTR", 100)).isTrue();
        assertThat(passes.recordSubscription(42, first, "XTR", 100, "old", now + 86400, true, true)).isTrue();
        db.update("UPDATE recap_orders SET remaining=0 WHERE owner=42");
        String next = subscriptions.restart(42, plan, subscriptions.state(42));
        assertThat(passes.approveSubscription(42, next, "b", "XTR", 100)).isTrue();
        assertThat(passes.recordSubscription(42, next, "XTR", 100, "new", now + 2592000, true, true)).isTrue();
        assertThat(passes.refundSubscription(42, next, "XTR", 100, "new")).isTrue();
        assertThatThrownBy(() -> subscriptions.checkout(42, plan))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThat(bot.hasUpgrade(42)).isFalse();
        subscriptions.claimRenewalCancellations().forEach(subscriptions::renewalCancelled);
        assertThat(bot.hasUpgrade(42)).isTrue();
        assertThat(bot.subscription(42, "ai:upgrades", 99)).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(99), anyString(), markup.capture());
        assertThat(markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData).toList()).contains("ai:plan:start", "ai:plan:plus");
        String retry = subscriptions.checkout(42, plan);
        db.update("UPDATE recap_orders SET remaining=1 WHERE charge='old'");
        assertThat(passes.approveSubscription(42, retry, "c", "XTR", 100)).isFalse();
        db.update("UPDATE recap_orders SET remaining=0 WHERE charge='old'");
        assertThat(passes.approveSubscription(42, retry, "c", "XTR", 100)).isTrue();
        assertThat(passes.recordSubscription(42, retry, "XTR", 100, "retry", now + 2592000, true, true)).isTrue();
        assertThat(passes.recordSubscription(42, retry, "XTR", 100, "retry", now + 2592000, true, true)).isFalse();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
    }

    @Test
    void legacyUpgradeLinkWithRemainingTokensOffersOnlyHigherPlans() {
        assertThat(bot.hasUpgrade(42)).isFalse();
        activate();
        assertThat(bot.hasUpgrade(42)).isTrue();
        bot.startFromRecap(42, 99, new BotAiFlow.ResultCard("❗", java.util.List.of()));
        assertThat(bot.subscription(42, "ai:upgrades", 99)).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(99), anyString(), markup.capture());
        var actions = markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData).toList();
        assertThat(actions).contains("ai:plan:upgrade:plus", "ai:plan:upgrade:pro", "ai:plan:upgrade:max")
                .doesNotContain("ai:plan:start", "ai:sub:manage", "ai:plan:downgrade:start");
        assertThat(actions).contains("ai:backrecap");
        assertThat(bot.subscription(42, "ai:plan:upgrade:plus", 99)).isTrue();
        verify(messenger, times(2)).editMessage(eq(42L), eq(99), anyString(), markup.capture());
        assertThat(markup.getValue().getKeyboard().getLast().getFirst().getCallbackData()).isEqualTo("ai:upgrades");
        db.update("UPDATE recap_plans SET enabled=0 WHERE id<>'start'");
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(bot.subscription(42, "ai:upgrades")).isTrue();
        verify(messenger).sendSensitive(eq(42L), anyString(), isNull());
    }

    @Test
    void staleUpgradeButtonCannotSellWithoutSubscriptionOrWhilePaused() throws Exception {
        assertThat(bot.subscription(42, "ai:upgrades", 99)).isTrue();
        verify(messenger).editMessage(eq(42L), eq(99), contains("недоступен"), any());
        activate();
        db.update("UPDATE recap_plans SET price=100 WHERE id<>'free'");
        assertThat(bot.hasUpgrade(42)).isFalse();
        db.update("UPDATE recap_plans SET price=300 WHERE id='plus'");
        assertThat(bot.hasUpgrade(42)).isTrue();
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(bot.subscription(42, "ai:upgrades", 99)).isTrue();
        verify(messenger).editMessage(eq(42L), eq(99), contains("скоро появятся"), any());
        verify(client, never()).execute(any(CreateInvoiceLink.class));
    }

    @Test
    void noUpgradeIsOfferedWhenRecurringBillingIsUnavailable() {
        var billing = mock(RecapPasses.class);
        var legacy = new BotStars(client, passes, null, null, messenger, gate);
        var disabled = new BotStars(client, billing, null, null, messenger, gate, subscriptions);
        assertThat(legacy.hasUpgrade(42)).isFalse();
        assertThat(disabled.hasUpgrade(42)).isFalse();
        verify(billing, never()).recurringSalesOpen();
    }

    @Test
    void upgradesOpenedFromCompletedAnswerKeepFilterOnBack() {
        activate();
        when(messenger.sendWithKeyboardGetId(eq(42L), anyString(), any())).thenReturn(123);
        assertThat(bot.subscription(42, "ai:upgrades")).isTrue();
        assertThat(bot.subscription(42, "ai:plan:upgrade:plus", 123)).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(123), anyString(), markup.capture());
        assertThat(markup.getValue().getKeyboard().getLast().getFirst().getCallbackData()).isEqualTo("ai:upgrades");
    }

    @Test
    void allTariffsOpenCheckoutWithInternalTermsAndSupport() {
        assertThat(subscriptions.plans()).hasSize(4);
        for (var plan : subscriptions.plans()) {
            assertThat(bot.subscription(42, "ai:plans")).isTrue();
            String action = renderedButton(plan.id() + " ·").getCallbackData();
            assertThat(action).isEqualTo("ai:plan:" + plan.id());
            assertThat(bot.subscription(42, action)).isTrue();
            assertThat(renderedButton("Принимаю условия").getUrl()).isEqualTo("https://t.me/$fixture");
            assertThat(renderedButton("Условия").getCallbackData()).isEqualTo("billing:terms");
            assertThat(renderedButton("Поддержка").getCallbackData()).isEqualTo("billing:support");
        }
        bot.support(42, "/terms");
        var terms = ArgumentCaptor.forClass(String.class);
        var buttons = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).sendAiStatusGetId(eq(42L), terms.capture(), buttons.capture());
        assertThat(terms.getValue()).startsWith("📄 Условия подписки\n\n")
                .contains("всей доступной истории", "30 дней с момента оплаты", "каждого оплаченного периода", "при автопродлении",
                        "как есть", "независим от Telegram", "/paysupport")
                .doesNotContain("@", "ИИ", "http");
        assertThat(buttons.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData)).containsExactly("billing:support", "billing:back");
        bot.support(42, "/paysupport");
        var keyboard = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).sendSensitive(eq(42L), eq("Пришлите в чат ваше сообщение (до 2000 символов)."), keyboard.capture());
        assertThat(keyboard.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData)).containsExactly("billing:back");
    }

    @Test
    void recurringReceiptAndRenewalSurviveDuplicateTelegramEvents() throws Exception {
        assertThat(bot.subscription(42, "ai:plans")).isTrue();
        assertThat(renderedButton("Назад").getCallbackData()).isEqualTo(BotKeyboards.SETTINGS_BACK);
        assertThat(bot.subscription(42, renderedButton("start · 100 ⭐ / 30 дней").getCallbackData())).isTrue();
        assertThat(renderedButton("Условия").getCallbackData()).isEqualTo("billing:terms");
        assertThat(renderedButton("Поддержка").getCallbackData()).isEqualTo("billing:support");
        assertThat(renderedButton("Принимаю условия").getUrl()).isEqualTo("https://t.me/$fixture");
        assertThat(renderedButton("Назад").getCallbackData()).isEqualTo("ai:plans");
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        var link = invoice.getValue();
        assertThat(link.getDescription()).contains("всей доступной истории");
        assertThat(link.getSubscriptionPeriod()).isEqualTo(2_592_000);
        assertThat(link.getCurrency()).isEqualTo("XTR");
        assertThat(link.getPrices().getFirst().getAmount()).isEqualTo(100);
        String payload = link.getPayload();
        var checkout = json.readValue("""
                {"update_id":99,"pre_checkout_query":{"id":"query","from":{"id":42,"is_bot":false,"first_name":"Buyer"},
                 "currency":"XTR","total_amount":100,"invoice_payload":"%s"}}
                """.formatted(payload), Update.class);
        assertThat(bot.handle(checkout)).isTrue();
        assertThat(passes.active(42)).isEmpty();
        int expires = db.queryForObject("SELECT unixepoch()+2591900", Integer.class);
        Update first = payment(payload, "charge-a", true, expires);
        var access = new ExportAccess(db);
        assertThat(access.historyLocked(42)).isTrue();
        bot.handle(first);
        bot.handle(first);
        assertThat(access.historyLocked(42)).isFalse();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
        db.update("UPDATE recap_orders SET created=unixepoch()-3600,remaining=7");
        passes.purgeExpiredDrafts();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(7);
        db.update("INSERT INTO recap_overrides VALUES(42,'start',120)");
        var renewal = payment(payload, "charge-b", false, expires + 2592000);
        bot.handle(renewal);
        bot.handle(renewal);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_orders", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT remaining FROM recap_orders WHERE charge='charge-b'", Integer.class))
                .isEqualTo(120);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(7);
        assertThat(subscriptions.state(42).charge()).isEqualTo("charge-a");
    }

    @Test
    void changedQuotaInvalidatesUnpaidInvoice() {
        String payload = subscriptions.checkout(42, subscriptions.plan("start"));
        db.update("INSERT INTO recap_overrides VALUES(42,'start',0)");
        assertThat(passes.approveSubscription(42,payload,"stale","XTR",100)).isFalse();
    }

    @Test
    void stalePricesAndOverlappingOrUnrelatedCheckoutsAreRejected() {
        var start = subscriptions.plan("start");
        String payload = subscriptions.checkout(42, start);
        assertThat(passes.approveSubscription(43, payload, "wrong", "XTR", 100)).isFalse();
        assertThat(passes.approveSubscription(42, payload, "wrong", "USD", 100)).isFalse();
        assertThat(passes.approveSubscription(42, payload, "wrong", "XTR", 99)).isFalse();
        db.update("UPDATE recap_plans SET price=120,revision=revision+1 WHERE id='start'");
        assertThat(passes.approveSubscription(42, payload, "stale", "XTR", 100)).isFalse();
    }

    @Test
    void samePriceIsNotAnUpgrade() throws Exception {
        activate();
        db.update("UPDATE recap_plans SET price=100 WHERE id='plus'");
        assertThat(bot.subscription(42, "ai:plans")).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger, atLeastOnce()).trySendWithKeyboardOutcome(eq(42L), anyString(), markup.capture());
        assertThat(markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData)).doesNotContain("ai:plan:upgrade:plus");
    }

    private int activate() {
        var plan = subscriptions.plan("start");
        String payload = subscriptions.checkout(42, plan);
        String other = subscriptions.checkout(42, plan);
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",100)).isTrue();
        assertThat(passes.approveSubscription(42,other,"overlap","XTR",100)).isFalse();
        int expires = db.queryForObject("SELECT unixepoch()+1296000",Integer.class);
        assertThat(passes.recordSubscription(42,payload,"XTR",100,"initial",expires,true,true)).isTrue();
        assertThat(passes.approveSubscription(42,other,"late","XTR",100)).isFalse();
        assertThat(passes.recordSubscription(42,other,"XTR",100,"stray",expires,true,false)).isFalse();
        return expires;
    }

    @Test
    void exhaustedAnswerOffersEveryPlanAndOneRenewalToggle() {
        activate();
        db.update("UPDATE recap_orders SET remaining=0");
        bot.startFromRecap(42, 99, new BotAiFlow.ResultCard("❗", java.util.List.of()));
        assertThat(bot.subscription(42, "ai:upgrades", 99)).isTrue();
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).editMessage(eq(42L), eq(99), contains("Осталось 0 из 100"), markup.capture());
        var actions = markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData).toList();
        assertThat(actions).containsOnlyOnce("ai:backrecap", BotStars.renewalAction(subscriptions.state(42), true))
                .doesNotContain("ai:sub:manage");
        assertThat(actions.stream().filter(a -> a.startsWith("ai:plan:replace:"))).hasSize(4);
    }

    @Test
    void subscriptionSeparatesEarlierTokensFromCurrentPlan() throws Exception {
        int firstEnd = activate();
        db.update("UPDATE recap_orders SET remaining=40");
        String plus = subscriptions.upgrade(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, plus, "upgrade", "XTR", 300)).isTrue();
        assertThat(passes.recordSubscription(42, plus, "XTR", 300, "second", firstEnd + 1209600, true, true)).isTrue();

        String earlier = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
                .withLocale(BotLanguage.RU.getLocale()).withZone(java.time.ZoneOffset.UTC)
                .format(java.time.Instant.ofEpochSecond(firstEnd));
        bot.subscription(42, "ai:plans", 40);
        var body = ArgumentCaptor.forClass(String.class);
        verify(messenger).editMessage(eq(42L), eq(40), body.capture(), any());
        assertThat(body.getValue()).contains("320 из 320", "40", earlier).doesNotContain("420");

        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), true), 41);
        verify(messenger).editMessage(eq(42L), eq(41), body.capture(), any());
        assertThat(body.getValue()).contains("Автопродление отключено").doesNotContain("токены доступны до");

        db.update("UPDATE recap_orders SET remaining=0 WHERE plan_id='start'");
        bot.subscription(42, "ai:plans", 42);
        verify(messenger).editMessage(eq(42L), eq(42), body.capture(), any());
        assertThat(body.getValue()).contains("320 из 320").doesNotContain(earlier);
    }

    @Test
    void zeroPersonalQuotaCanSwitchToCheaperPlanNow() throws Exception {
        db.update("INSERT INTO recap_overrides VALUES(42,'max',0)");
        var max = subscriptions.plan(42L, "max");
        String initial = subscriptions.checkout(42, max);
        int end = db.queryForObject("SELECT unixepoch()+1296000", Integer.class);
        assertThat(passes.approveSubscription(42, initial, "pay", "XTR", max.price())).isTrue();
        assertThat(passes.recordSubscription(42, initial, "XTR", max.price(), "max", end, true, true)).isTrue();
        assertThat(bot.hasUpgrade(42)).isTrue();
        bot.subscription(42, "ai:plans");
        String action = renderedButton("Start ·").getCallbackData();
        assertThat(action).startsWith("ai:plan:replace:");
        bot.subscription(42, action);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        assertThat(passes.approveSubscription(42, invoice.getValue().getPayload(), "switch", "XTR", 100)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void renewalWindowBlocksInvoicesBeforeTelegram(boolean spent) throws Exception {
        activate();
        db.update("UPDATE recap_orders SET expires=unixepoch()+700, remaining=?", spent ? 0 : 20);
        db.update("UPDATE recap_recurring SET expires=(SELECT expires FROM recap_orders)");
        var state = subscriptions.state(42);
        var target = subscriptions.plan("plus");
        String action = org.springframework.test.util.ReflectionTestUtils.invokeMethod(BotStars.class, "planAction",
                spent ? "ai:plan:replace:" : "ai:plan:upgrade:confirm:", state, target);
        bot.subscription(42, action, 44);
        verify(client, never()).execute(any(CreateInvoiceLink.class));
        verify(messenger).editMessage(eq(42L), eq(44), contains("15"), any());
        assertThatThrownBy(() -> {
            if (spent) subscriptions.restart(42, target, state);
            else subscriptions.upgrade(42, target, state);
        }).isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);

        assertThat(bot.hasUpgrade(42)).isFalse();
        bot.subscription(42, "ai:upgrades", 45);
        verify(messenger).editMessage(eq(42L), eq(45), contains("15"), any());
        bot.subscription(42, "ai:plan:upgrade:plus", 46);
        verify(messenger).editMessage(eq(42L), eq(46), contains("15"), any());
        bot.subscription(42, "ai:plans");
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), contains("15"), markup.capture());
        assertThat(markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData))
                .contains(BotStars.renewalAction(state, true))
                .noneMatch(a -> a.startsWith("ai:plan:replace:") || a.startsWith("ai:plan:upgrade:"));
        assertThat(subscriptions.setCancelled(42, state.charge(), true)).isTrue();
        assertThat(bot.hasUpgrade(42)).isTrue();
        bot.subscription(42, "ai:plans");
        assertThat(renderedButton(spent ? "Plus ·" : "Повысить").getCallbackData())
                .startsWith(spent ? "ai:plan:replace:" : "ai:plan:upgrade:");
    }

    @Test
    void prepaidRenewalKeepsTheActivePeriodAndItsOwnTokenExpiry() {
        int end = activate();
        db.update("UPDATE recap_orders SET remaining=17");
        String payload = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        assertThat(passes.recordSubscription(42, payload, "XTR", 100, "renew", end + 2592000, true, false)).isTrue();
        String until = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
                .withLocale(BotLanguage.RU.getLocale()).withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochSecond(end));
        bot.subscription(42, "ai:plans", 44);
        var body = ArgumentCaptor.forClass(String.class);
        verify(messenger).editMessage(eq(42L), eq(44), body.capture(), any());
        assertThat(body.getValue()).contains("17 из 100", until).doesNotContain("с прошлого тарифа");
        assertThat(bot.hasUpgrade(42)).isFalse();
    }

    @Test
    void futureCreditBlocksRestartOnlyForItsOwnerWithoutInflatingDisplayedBalance() {
        activate();
        db.update("UPDATE recap_orders SET remaining=0");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('future',42,100,100,1024,unixepoch(),100,'next',unixepoch()+3000000,'start')
                """);
        var balance = subscriptions.balance(42);
        assertThat(balance.exhausted()).isFalse();
        assertThat(balance.remaining()).isZero();
        assertThat(balance.previous()).isEmpty();
        db.update("UPDATE recap_orders SET owner=43 WHERE id='future'");
        assertThat(subscriptions.balance(42).exhausted()).isTrue();
    }

    @Test
    void missingOrFutureOrderCannotBeMistakenForZeroPersonalQuota() {
        activate();
        db.update("UPDATE recap_orders SET remaining=0,expires=unixepoch()+2600000");
        db.update("UPDATE recap_recurring SET expires=(SELECT expires FROM recap_orders)");
        assertThat(subscriptions.balance(42).exhausted()).isFalse();
        db.update("UPDATE recap_recurring SET expires=unixepoch()+6000");
        db.update("UPDATE recap_orders SET expires=unixepoch()+5000");
        assertThat(subscriptions.balance(42).exhausted()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "delivery"})
    void replacementWaitsForFinalCostButDoesNotBlockRenewalControls(String stage) {
        activate();
        var plus = subscriptions.plan("plus");
        var start = subscriptions.plan("start");
        var state = subscriptions.state(42);
        var upgrade = subscriptions.upgrade(42, plus);
        db.update("UPDATE recap_orders SET remaining=0");
        var restart = subscriptions.restart(42, start, state);
        // A credit returned after the invoice was issued is now reserved by a new recap.
        db.update("UPDATE recap_orders SET remaining=1");
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(db.getDataSource());
        var vault = RecapPassesTest.vault(db);
        var quota = new RecapQuota(db, vault);
        var export = vault.register(42, "fixture".getBytes());
        var model = new AiProviders.Model("managed", 1024, null, null);
        var pass = passes.active(42).orElseThrow();
        quota.enqueue(42, pass, export, "summary", model, false, false, 1, 1);
        assertThat(bot.hasUpgrade(42)).isTrue();
        var job = quota.pending().getFirst();
        quota.reserve(job, 100);
        String delivery = stage.equals("delivery") ? quota.checkpoint(job, 100, 0, 10, () ->
                vault.rememberRecap(42, export, new AiVault.Credential("managed", pass.id(), true),
                        "summary", false, model, "answer")) : null;
        assertThat(subscriptions.balance(42).remaining()).isZero();
        assertThat(passes.approveSubscription(42, restart, "same", "XTR", 100)).isFalse();
        assertThat(passes.approveSubscription(42, upgrade, "up", "XTR", 300)).isFalse();
        assertThat(bot.hasUpgrade(42)).isFalse();
        assertThat(subscriptions.balance(42).exhausted()).isFalse();
        assertThatThrownBy(() -> subscriptions.upgrade(42, plus))
                .isInstanceOf(AiVault.Unavailable.class);
        assertThatThrownBy(() -> subscriptions.restart(42, start, state))
                .isInstanceOf(AiVault.Unavailable.class);
        bot.subscription(42, "ai:plans");
        assertThat(renderedButton("Отключить автопродление").getCallbackData()).startsWith("ai:sub:cancel:");
        if (delivery != null) {
            assertThat(quota.delivered(42, export, delivery)).isTrue();
            assertThat(subscriptions.balance(42).exhausted()).isTrue();
            assertThat(passes.approveSubscription(42, restart, "after", "XTR", 100)).isTrue();
        } else {
            quota.release(job);
            assertThat(subscriptions.balance(42).remaining()).isOne();
            assertThat(passes.approveSubscription(42, restart, "after", "XTR", 100)).isFalse();
            assertThat(bot.hasUpgrade(42)).isTrue();
            assertThat(passes.approveSubscription(42, upgrade, "after", "XTR", 300)).isTrue();
        }
    }

    @Test
    void restartRechecksReservedTokensAndAutomaticRenewalWindow() {
        activate();
        var plan = subscriptions.plan("start");
        var state = subscriptions.state(42);
        assertThatThrownBy(() -> subscriptions.restart(42, plan, state))
                .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        db.update("UPDATE recap_orders SET remaining=0");
        var draft = subscriptions.restart(42, plan, state);
        db.update("""
                INSERT INTO recap_jobs(owner,order_id,id,export_id,stage,question,bonus,ceiling,plan_id,bytes,period,screen)
                SELECT owner,id,'running','export','running',0,0,1,plan_id,1,expires,1 FROM recap_orders
                """);
        assertThat(passes.approveSubscription(42, draft, "busy", "XTR", 100)).isFalse();
        assertThat(subscriptions.balance(42).exhausted()).isFalse();
        db.update("DELETE FROM recap_jobs");
        assertThat(subscriptions.balance(42).exhausted()).isTrue();
        db.update("UPDATE recap_orders SET expires=unixepoch()+500");
        db.update("UPDATE recap_recurring SET expires=(SELECT expires FROM recap_orders)");
        assertThat(passes.approveSubscription(42, draft, "near", "XTR", 100)).isFalse();
        assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        String cancelled = subscriptions.restart(42, plan, subscriptions.state(42));
        assertThat(passes.approveSubscription(42, cancelled, "safe", "XTR", 100)).isTrue();
    }

    @Test
    void concurrentRestartAndUpgradeAuthorizeOnlyOneCharge() throws Exception {
        activate();
        var state = subscriptions.state(42);
        String upgrade = subscriptions.upgrade(42, subscriptions.plan("plus"));
        db.update("UPDATE recap_orders SET remaining=0");
        String restart = subscriptions.restart(42, subscriptions.plan("start"), state);
        var ready = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var same = pool.submit(() -> {
                ready.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return passes.approveSubscription(42, restart, "restart", "XTR", 100);
            });
            var higher = pool.submit(() -> {
                ready.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return passes.approveSubscription(42, upgrade, "upgrade", "XTR", 300);
            });
            assertThat(java.util.List.of(same.get(), higher.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(db.queryForObject("""
                SELECT count(*) FROM recap_checkouts WHERE owner=42 AND reserved_until>unixepoch()
                """, Integer.class)).isOne();
    }

    @Test
    void automaticRenewalArrivingBeforeRestartKeepsOneContract() {
        int end = activate();
        db.update("UPDATE recap_orders SET remaining=0");
        String original = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        String draft = subscriptions.restart(42, subscriptions.plan("plus"), subscriptions.state(42));
        assertThat(passes.approveSubscription(42, draft, "restart", "XTR", 300)).isTrue();
        assertThat(passes.settle(42, original, "XTR", 100, "auto", end+2592000, true, false))
                .isEqualTo(RecapPasses.Settlement.APPLIED);
        assertThat(passes.settle(42, draft, "XTR", 300, "late", end+1296000, true, true))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(subscriptions.state(42).charge()).isEqualTo("initial");
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "late"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "plus", "max"})
    void exhaustedPlanCanRestartOrSwitchExactlyOnce(String original) throws Exception {
        var old = subscriptions.plan(original);
        String initial = subscriptions.checkout(42, old);
        int end = db.queryForObject("SELECT unixepoch()+1296000", Integer.class);
        assertThat(passes.approveSubscription(42, initial, "initial", "XTR", old.price())).isTrue();
        assertThat(passes.recordSubscription(42, initial, "XTR", old.price(), "old", end, true, true)).isTrue();
        db.update("UPDATE recap_orders SET remaining=0");
        assertThat(bot.hasUpgrade(42)).isTrue();
        bot.subscription(42, "ai:plans");
        String action = renderedButton("Start ·").getCallbackData();
        assertThat(action).startsWith("ai:plan:replace:").hasSizeLessThanOrEqualTo(64);
        assertThat(renderedButton("Обновить").getText()).containsIgnoringCase(original);
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42, action);
        bot.subscription(42, action);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client, times(2)).execute(invoice.capture());
        verify(client, never()).execute(any(EditUserStarSubscription.class));
        String first = invoice.getAllValues().getFirst().getPayload();
        String other = invoice.getValue().getPayload();
        assertThat(invoice.getValue().getSubscriptionPeriod()).isEqualTo(2592000);
        db.update("UPDATE recap_orders SET remaining=1");
        assertThat(passes.approveSubscription(42, first, "first", "XTR", 100)).isFalse();
        db.update("UPDATE recap_orders SET remaining=0");
        assertThat(passes.approveSubscription(42, first, "first", "XTR", 100)).isTrue();
        assertThat(passes.approveSubscription(42, first, "retry", "XTR", 100)).isFalse();
        assertThat(passes.approveSubscription(42, other, "second", "XTR", 100)).isFalse();
        var receipt = payment(first, "fresh", true, end+1296000);
        bot.handle(receipt);
        bot.handle(receipt);
        bot.cancelUpgradedRenewals();
        verify(client).execute(EditUserStarSubscription.builder().userId(42L)
                .telegramPaymentChargeId("old").isCanceled(true).build());
        assertThat(passes.approveSubscription(42, other, "late", "XTR", 100)).isFalse();
        assertThat(passes.settle(42, initial, "XTR", old.price(), "late-auto", end+2592000, true, false))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(subscriptions.state(42).charge()).isEqualTo("fresh");
        assertThat(subscriptions.balance(42)).isEqualTo(new RecapSubscriptions.Balance(100, 100, end + 1296000, false, false, java.util.List.of()));
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
        bot.subscription(42, action);
        verify(client, times(2)).execute(any(CreateInvoiceLink.class));
    }

    @Test
    void upgradeRequiresConsentAndCannotReactivateOldContract() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        assertThat(bot.subscription(42, "ai:plans")).isTrue();
        assertThat(bot.subscription(42, renderedButton("plus ·").getCallbackData())).isTrue();
        assertThat(renderedButton("Назад").getCallbackData()).isEqualTo("ai:plans");
        String confirm = renderedButton("Подтвердить повышение").getCallbackData();
        bot.subscription(42,"ai:plan:upgrade:confirm:plus:0:"+end);
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        bot.subscription(42, confirm);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        var link = invoice.getValue();
        assertThat(link.getSubscriptionPeriod()).isEqualTo(2592000);
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        int amount = link.getPrices().getFirst().getAmount();
        assertThat(amount).isEqualTo(300);
        String payload = link.getPayload();
        assertThat(passes.approveSubscription(42,payload,"up","XTR",amount)).isTrue();
        var receipt = payment(payload,"supplement",true,end+1296000);
        receipt.getMessage().getSuccessfulPayment().setTotalAmount(amount);
        bot.handle(receipt);
        bot.handle(receipt);
        assertThat(subscriptions.state(42).expires()).isEqualTo(end+1296000);
        assertThat(subscriptions.state(42).changedPlan()).isFalse();
        bot.cancelUpgradedRenewals();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        verify(client).execute(EditUserStarSubscription.builder().userId(42L)
                .telegramPaymentChargeId("initial").isCanceled(true).build());
        bot.subscription(42, "ai:plans");
        bot.subscription(42, renderedButton("start ·").getCallbackData());
        bot.subscription(42, renderedButton("Подтвердить переход").getCallbackData());
        assertThat(subscriptions.state(42).pending()).isEqualTo("start");
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
    }

    @Test
    void twoImmediateUpgradesKeepIndependentBalancesAndRefundOnlyOnePeriod() {
        int end = activate() + 1296000;
        String plus = subscriptions.upgrade(42,subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42,plus,"a","XTR",300)).isTrue();
        assertThat(passes.recordSubscription(42,plus,"XTR",300,"second",end,true,true)).isTrue();
        String pro = subscriptions.upgrade(42,subscriptions.plan("pro"));
        assertThat(passes.approveSubscription(42,pro,"b","XTR",1000)).isTrue();
        assertThat(passes.recordSubscription(42,pro,"XTR",1000,"third",end,true,true)).isTrue();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(1520);
        assertThat(passes.refundSubscription(42,plus,"XTR",300,"second")).isTrue();
        assertThat(subscriptions.state(42).charge()).isEqualTo("third");
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(1200);
        assertThat(passes.recordSubscription(42,pro,"XTR",1000,"renewed",end+2592000,true,false)).isTrue();
        assertThat(subscriptions.state(42).expires()).isEqualTo(end+2592000);
    }

    @Test
    void invalidOrStalePlanChangesCannotCreateAnInvoiceOrAlterTheContract() {
        var plus = subscriptions.plan("plus");
        var start = subscriptions.plan("start");
        assertThat(subscriptions.scheduleDowngrade(42, null, "start")).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> subscriptions.previewUpgrade(42, plus))
                .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        activate();
        var original = subscriptions.state(42);
        db.update("UPDATE recap_plans SET revision=revision+1, quota=quota+1 WHERE id='plus'");
        var cheaper = new RecapSubscriptions.Plan("plus", 99, 320, 1);
        for (var invalid : new RecapSubscriptions.Plan[]{null, start, cheaper, plus}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> subscriptions.upgrade(42, invalid))
                    .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        }
        db.update("UPDATE recap_sales SET paused=1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> subscriptions.upgrade(42, subscriptions.plan("plus")))
                .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        assertThat(subscriptions.state(42)).isEqualTo(original);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_checkouts WHERE replaces_charge IS NOT NULL",
                Integer.class)).isZero();
    }

    @Test
    void renewalAfterExpiryAndNewPurchaseCannotCreateTwoLiveContracts() {
        activate();
        String old = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        db.update("UPDATE recap_orders SET expires=unixepoch()-1");
        db.update("UPDATE recap_recurring SET expires=unixepoch()-1");
        var fresh = subscriptions.checkout(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, fresh, "new", "XTR", 300)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000", Integer.class);
        assertThat(passes.settle(42, fresh, "XTR", 300, "current", end, true, true))
                .isEqualTo(RecapPasses.Settlement.APPLIED);
        assertThat(passes.settle(42, old, "XTR", 100, "delayed", end - 1, true, false))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(passes.settle(42, old, "XTR", 100, "delayed", end - 1, true, false))
                .isEqualTo(RecapPasses.Settlement.IGNORED);
        assertThat(subscriptions.state(42).charge()).isEqualTo("current");
        assertThat(subscriptions.balance(42).remaining()).isEqualTo(320);
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
        approveRefund("delayed");
    }

    @Test
    void delayedInitialPurchaseCannotLeaveTwoRenewingContracts() throws Exception {
        var start = subscriptions.plan("start");
        String late = subscriptions.checkout(42, start);
        assertThat(passes.approveSubscription(42, late, "first", "XTR", 100)).isTrue();
        db.update("UPDATE recap_checkouts SET reserved_until=0 WHERE payload=?", late);
        String paid = subscriptions.checkout(42, start);
        assertThat(passes.approveSubscription(42, paid, "second", "XTR", 100)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000", Integer.class);
        bot.handle(payment(paid, "paid", true, end));
        db.execute("""
                CREATE TRIGGER reject_review BEFORE INSERT ON recap_payment_review
                BEGIN SELECT RAISE(ABORT, 'fixture'); END
                """);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bot.handle(payment(late, "late", true, end-901)))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
        assertThat(db.queryForObject("SELECT first_charge FROM recap_checkouts WHERE payload=?", String.class, late))
                .isNull();
        db.execute("DROP TRIGGER reject_review");
        bot.handle(payment(late, "late", true, end-901));
        bot.handle(payment(late, "late", true, end-901));
        assertThat(subscriptions.state(42).charge()).isEqualTo("paid");
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
        approveRefund("late");
        assertThat(passes.claimPaymentRefunds()).extracting(RecapPasses.ApprovedRefund::charge)
                .containsExactly("late");
        assertThat(subscriptions.claimRenewalCancellations()).extracting(RecapSubscriptions.RenewalCancellation::charge)
                .containsExactly("late");
    }

    @Test
    void delayedSecondUpgradeCannotLeaveTwoRenewingContracts() throws Exception {
        int end = activate() + 1296000;
        var late = subscriptions.upgrade(42,subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42,late,"a","XTR",300)).isTrue();
        db.update("UPDATE recap_checkouts SET reserved_until=0 WHERE payload=?",late);
        var paid = subscriptions.upgrade(42,subscriptions.plan("pro"));
        assertThat(passes.approveSubscription(42,paid,"b","XTR",1000)).isTrue();
        assertThat(passes.recordSubscription(42,paid,"XTR",1000,"paid",end,true,true)).isTrue();
        var receipt = payment(late,"late",true,end);
        receipt.getMessage().getSuccessfulPayment().setTotalAmount(300);
        bot.handle(receipt);
        bot.handle(receipt);
        assertThat(subscriptions.state(42).charge()).isEqualTo("paid");
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(1200);
        approveRefund("late");
        assertThat(passes.claimPaymentRefunds()).extracting(RecapPasses.ApprovedRefund::charge).containsExactly("late");
        assertThat(subscriptions.claimRenewalCancellations()).extracting(RecapSubscriptions.RenewalCancellation::charge)
                .containsExactlyInAnyOrder("initial","late");
    }

    private void approveRefund(String charge) {
        assertThat(passes.claimPaymentRefunds()).isEmpty();
        assertThat(db.update("""
                INSERT INTO recap_refund_approvals(charge,owner,price,payload,kind,actor)
                SELECT charge,owner,price,payload,kind,'owner' FROM recap_refundable WHERE charge=?
                """, charge)).isOne();
    }

    @Test
    void approvedLegacyRefundPreservesTheAbsoluteTelegramExpiry() throws Exception {
        int end = activate();
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,checkout)
                VALUES('old',42,100,100,1024,unixepoch(),86,'old-charge',unixepoch()+5000,'checkout')
                """);
        approveRefund("old-charge");
        doReturn(true).when(client).execute(any(RefundStarPayment.class));
        bot.refundApprovedPayments();
        assertThat(db.queryForObject("SELECT expires FROM recap_orders WHERE charge='initial'", Integer.class))
                .isEqualTo(end);
    }

    @Test
    void approvedHistoricRefundWithoutCheckoutIsRecordedOnce() throws Exception {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES('old',42,100,100,1024,unixepoch(),86,'old-charge',unixepoch()+5000)
                """);
        approveRefund("old-charge");
        doReturn(true).when(client).execute(any(RefundStarPayment.class));
        bot.refundApprovedPayments();
        db.update("UPDATE recap_refund_approvals SET retry_after=0");
        bot.refundApprovedPayments();
        assertThat(db.queryForObject("SELECT refunded FROM recap_orders WHERE charge='old-charge'", Integer.class))
                .isOne();
        verify(client).execute(any(RefundStarPayment.class));
    }

    @Test
    void approvedRefundReconcilesAConfirmedPriorSuccessAfterLostResponse() throws Exception {
        activate();
        approveRefund("initial");
        var already = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        when(already.getErrorCode()).thenReturn(400);
        when(already.getApiResponse()).thenReturn("Bad Request: CHARGE_ALREADY_REFUNDED");
        doThrow(already).when(client).execute(any(RefundStarPayment.class));
        bot.refundApprovedPayments();
        assertThat(passes.active(42)).isEmpty();
        db.update("UPDATE recap_refund_approvals SET retry_after=0");
        assertThat(passes.claimPaymentRefunds()).isEmpty();
    }

    @Test
    void paidSubscriptionRequiresApprovalAndOnlyRefundsOnce() throws Exception {
        activate();
        bot.refundApprovedPayments();
        verify(client, never()).execute(any(RefundStarPayment.class));
        approveRefund("initial");
        doReturn(true).when(client).execute(any(RefundStarPayment.class));
        bot.refundApprovedPayments();
        db.update("UPDATE recap_refund_approvals SET retry_after=0");
        bot.refundApprovedPayments();
        verify(client).execute(RefundStarPayment.builder().userId(42L).telegramPaymentChargeId("initial").build());
        assertThat(passes.active(42)).isEmpty();
    }

    @Test
    void renewalCrossingAManagedUpgradeIsRefundedInsteadOfReplacingTheNewTier() throws Exception {
        int end = activate();
        String original = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        String payload = subscriptions.upgrade(42, subscriptions.plan("plus"));
        int amount = 300;
        assertThat(passes.approveSubscription(42, payload, "upgrade", "XTR", amount)).isTrue();
        assertThat(passes.recordSubscription(42, payload, "XTR", amount, "upgrade-receipt",end+1296000,true,true)).isTrue();

        var renewal = payment(original, "crossed-renewal", false, end + 2592000);
        assertThat(bot.handle(renewal)).isTrue();
        assertThat(bot.handle(renewal)).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
        assertThat(subscriptions.state(42).expires()).isEqualTo(end+1296000);
        assertThat(db.queryForObject("SELECT count(*) FROM recap_payment_review WHERE charge='crossed-renewal' AND retry_after IS NULL",
                Integer.class)).isOne();

        doReturn(true).when(client).execute(any(RefundStarPayment.class));
        approveRefund("crossed-renewal");
        bot.refundApprovedPayments();
        verify(client).execute(RefundStarPayment.builder().userId(42L).telegramPaymentChargeId("crossed-renewal").build());
        assertThat(db.queryForObject("SELECT count(*) FROM recap_refunds WHERE charge='crossed-renewal'", Integer.class)).isOne();
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
    }

    @Test
    void malformedReceiptsNeverEnterThePaymentReviewQueue() throws Exception {
        String payload = subscriptions.checkout(42, subscriptions.plan("start"));
        assertThat(passes.approveSubscription(42, payload, "approved", "XTR", 100)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+1296000", Integer.class);
        var wrongCurrency = payment(payload, "wrong-currency", true, end);
        wrongCurrency.getMessage().getSuccessfulPayment().setCurrency("USD");
        assertThat(bot.handle(wrongCurrency)).isTrue();
        var blankCharge = payment(payload, " ", true, end);
        assertThat(bot.handle(blankCharge)).isTrue();
        var missingCharge = payment(payload, "unused", true, end);
        missingCharge.getMessage().getSuccessfulPayment().setTelegramPaymentChargeId(null);
        assertThat(bot.handle(missingCharge)).isTrue();

        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_payment_review", Integer.class)).isZero();
        assertThat(passes.active(42)).isEmpty();
        verifyNoInteractions(messenger);
    }

    @Test
    void unappliedRefundRetriesAndDoesNotNotifyTwiceWhenTelegramAlsoSendsAReceipt() throws Exception {
        int end = activate();
        String old = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        String upgrade = subscriptions.upgrade(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, upgrade, "upgrade", "XTR", 300)).isTrue();
        assertThat(passes.recordSubscription(42, upgrade, "XTR", 300, "replacement",
                end + 1_296_000, true, true)).isTrue();
        assertThat(bot.handle(payment(old, "crossed-renewal", false, end + 2_592_000))).isTrue();
        clearInvocations(messenger);
        doReturn(false).doAnswer(call -> {
            assertThat(bot.handle(refund(old, "crossed-renewal", 100))).isTrue();
            return true;
        }).when(client).execute(any(RefundStarPayment.class));

        approveRefund("crossed-renewal");
        bot.refundApprovedPayments();
        bot.refundApprovedPayments();
        verify(client).execute(any(RefundStarPayment.class));
        verify(messenger).awaitBotApiSlot(null);
        verifyNoMoreInteractions(messenger);
        db.update("UPDATE recap_refund_approvals SET retry_after=0 WHERE charge='crossed-renewal'");
        bot.refundApprovedPayments();
        bot.refundApprovedPayments();
        verify(client, times(2)).execute(any(RefundStarPayment.class));
        verify(messenger, times(2)).awaitBotApiSlot(null);
        verify(messenger).sendSensitive(eq(42L), anyString(), isNull());
        verifyNoMoreInteractions(messenger);
        assertThat(subscriptions.state(42).charge()).isEqualTo("replacement");
    }

    @Test
    void lateUpgradeReceiptIsRecordedOnceBeforeTelegramAcknowledgement() throws Exception {
        int end = activate();
        String payload = subscriptions.upgrade(42, subscriptions.plan("plus"));
        int amount = 300;
        assertThat(passes.approveSubscription(42, payload, "upgrade", "XTR", amount)).isTrue();
        db.update("UPDATE recap_checkouts SET purpose='upgrade' WHERE payload=?",payload);
        db.update("UPDATE recap_orders SET expires=unixepoch()-1 WHERE owner=42");
        clearInvocations(messenger);

        var receipt = payment(payload, "late-upgrade", false, end);
        var payment = receipt.getMessage().getSuccessfulPayment();
        payment.setIsRecurring(null);
        payment.setTotalAmount(amount);
        assertThat(bot.handle(receipt)).isTrue();
        assertThat(bot.handle(receipt)).isTrue();

        verify(messenger).sendSensitive(eq(42L), contains("проверяем"), isNull());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_payment_review WHERE charge='late-upgrade'",
                Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT plan_id FROM recap_orders WHERE owner=42", String.class))
                .isEqualTo("start");

        doThrow(new TelegramApiException("offline")).doReturn(true).when(client).execute(any(RefundStarPayment.class));
        approveRefund("late-upgrade");
        bot.refundApprovedPayments();
        bot.refundApprovedPayments();
        verify(client, times(1)).execute(any(RefundStarPayment.class));
        db.update("UPDATE recap_refund_approvals SET retry_after=0, attempts=8");
        bot.refundApprovedPayments();
        bot.refundApprovedPayments();
        var refunds = ArgumentCaptor.forClass(RefundStarPayment.class);
        verify(client, times(2)).execute(refunds.capture());
        assertThat(refunds.getValue().getTelegramPaymentChargeId()).isEqualTo("late-upgrade");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_refunds WHERE charge='late-upgrade'",
                Integer.class)).isOne();
    }

    @Test
    void cancelAndResumePreserveBalanceAndExpiry() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42, "ai:plans");
        bot.subscription(42, renderedButton("Отключить автопродление").getCallbackData());
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        bot.subscription(42, renderedButton("Назад").getCallbackData());
        bot.subscription(42, renderedButton("Включить автопродление").getCallbackData());
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(subscriptions.state(42).expires()).isEqualTo(end);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
    }

    // Simulate one-off upgrade invoices already approved before deployment.
    private String legacyUpgrade(String plan) {
        var payload = subscriptions.upgrade(42,subscriptions.plan(plan));
        db.update("""
                UPDATE recap_checkouts SET purpose='upgrade',price=100,pre_checkout='old',
                    quota_delta=quota-(SELECT plan_quota FROM recap_orders WHERE id=recap_checkouts.order_id),
                    period_seconds=1296000 WHERE payload=?
                """,payload);
        return payload;
    }

    @ParameterizedTest
    @CsvSource({"0,false,0", "1,false,1", "2,false,2", "0,true,0", "1,true,0", "2,true,1"})
    void refundOfLegacyUpgradeCannotReissueHeldCredits(int baseLeft, boolean delivered, int expected) {
        activate();
        var upgrade = legacyUpgrade("plus");
        assertThat(passes.recordUpgrade(42, upgrade, "XTR", 100, "upgrade")).isTrue();
        db.update("UPDATE recap_orders SET remaining=?+(SELECT quota_delta FROM recap_adjustments)", baseLeft);
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/ai-analysis.sql")).execute(db.getDataSource());
        var vault = RecapPassesTest.vault(db);
        var quota = new RecapQuota(db, vault);
        var export = vault.register(42, "fixture".getBytes());
        var model = new AiProviders.Model("managed", 1024, null, null);
        var pass = passes.active(42).orElseThrow();
        quota.enqueue(42, pass, export, "summary", model, false, false, 2, 1);
        var job = quota.pending().getFirst();
        quota.reserve(job, 30000);
        String delivery = delivered ? quota.checkpoint(job, 100, 0, 10, () ->
                vault.rememberRecap(42, export, new AiVault.Credential("managed", pass.id(), true),
                        "summary", false, model, "answer")) : null;
        assertThat(passes.refundSubscription(42, upgrade, "XTR", 100, "upgrade")).isTrue();
        assertThat(passes.refundSubscription(42, upgrade, "XTR", 100, "upgrade")).isFalse();
        quota = new RecapQuota(db, vault);
        if (delivered) assertThat(quota.delivered(42, export, delivery)).isTrue();
        else quota.release(job);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(expected);
    }

    @Test
    void legacyProratedUpgradeCannotChangeRenewalFromTheManagementScreen() throws Exception {
        activate();
        var upgrade = legacyUpgrade("plus");
        assertThat(passes.recordUpgrade(42, upgrade, "XTR", 100, "legacy-upgrade")).isTrue();
        assertThat(subscriptions.state(42).changedPlan()).isTrue();
        assertThat(bot.subscription(42, "ai:sub:manage")).isTrue();
        assertThat(renderedButton("Назад").getCallbackData()).isEqualTo("ai:plans");
        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), true))).isTrue();

        assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        assertThat(bot.subscription(42, "ai:sub:manage")).isTrue();
        assertThat(renderedButton("Назад").getCallbackData()).isEqualTo("ai:plans");
        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), false))).isTrue();
        verify(client, never()).execute(any(EditUserStarSubscription.class));
    }

    @Test
    void refundingOlderUpgradePreservesLaterPlanAndRollsBackToOriginalTier() {
        activate();
        var plus = legacyUpgrade("plus");
        assertThat(passes.recordUpgrade(42,plus,"XTR",100,"charge1")).isTrue();
        var pro = legacyUpgrade("pro");
        assertThat(passes.recordUpgrade(42,pro,"XTR",100,"charge2")).isTrue();
        assertThat(db.queryForObject("SELECT schedule_limit FROM recap_orders WHERE owner=42", Integer.class)).isEqualTo(50);
        assertThat(passes.refundSubscription(42,plus,"XTR",100,"charge1")).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("pro");
        assertThat(passes.refundSubscription(42,pro,"XTR",100,"charge2")).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("start");
        assertThat(db.queryForObject("SELECT schedule_limit FROM recap_orders WHERE owner=42", Integer.class)).isEqualTo(5);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
    }

    @Test
    void telegramRejectsInvalidAndBlockedPreCheckoutWithoutGrantingAccess() throws Exception {
        String payload=subscriptions.checkout(42,subscriptions.plan("start"));
        when(gate.isBlocked(42)).thenReturn(true);
        assertThat(bot.handle(checkout(payload,100))).isTrue();
        var answer=ArgumentCaptor.forClass(AnswerPreCheckoutQuery.class);
        verify(client).execute(answer.capture());
        assertThat(answer.getValue().getOk()).isFalse();
        when(gate.isBlocked(42)).thenReturn(false);
        assertThat(bot.handle(checkout("rs.unknown",100))).isTrue();
        verify(client,times(2)).execute(answer.capture());
        assertThat(passes.active(42)).isEmpty();
    }

    @Test
    void refundBeforePaymentAndDuplicateRefundNeverActivateSubscription() throws Exception {
        var plan=subscriptions.plan("start");
        String payload=subscriptions.checkout(42,plan);
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",100)).isTrue();
        assertThat(bot.handle(refund(payload,"refund-first",100))).isTrue();
        assertThat(bot.handle(payment(payload,"refund-first",true,(int)(System.currentTimeMillis()/1000+2592000)))).isTrue();
        assertThat(bot.handle(refund(payload,"refund-first",100))).isTrue();
        assertThat(passes.active(42)).isEmpty();
        verify(messenger).sendSensitive(eq(42L),anyString(),any());
    }

    @Test
    void pausedSalesAndTelegramInvoiceErrorsLeaveNoApprovedCheckout() throws Exception {
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(bot.subscription(42,"ai:plan:start")).isTrue();
        verify(client,never()).execute(any(CreateInvoiceLink.class));
        db.update("UPDATE recap_sales SET paused=0");
        doThrow(new TelegramApiException("offline")).when(client).execute(any(CreateInvoiceLink.class));
        assertThat(bot.subscription(42,"ai:plan:start")).isTrue();
        verify(messenger,times(2)).sendSensitive(eq(42L),anyString(),any());
        assertThat(db.queryForObject("SELECT count(*) FROM recap_checkouts WHERE pre_checkout IS NOT NULL",Integer.class)).isZero();
    }

    @Test
    void failedEditAndInvalidCallbackKeepRecurringStateUnchanged() throws Exception {
        activate();
        assertThat(bot.subscription(42,null)).isFalse();
        assertThat(bot.subscription(42,"invalid")).isFalse();
        doReturn(false).when(client).execute(any(EditUserStarSubscription.class));
        assertThat(bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), true))).isTrue();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(bot.subscription(42,"ai:plan:downgrade:invalid")).isTrue();
        assertThat(bot.subscription(42,"ai:plan:downgrade:confirm:plus")).isTrue();
        assertThat(subscriptions.state(42).pending()).isNull();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(bot.subscription(42,"ai:plan:upgrade:unknown")).isTrue();
    }

    @Test
    void emptySubscriptionOperationsFailCleanlyAndPausedPlanCannotCheckout() {
        assertThat(subscriptions.state(42)).isNull();
        assertThat(subscriptions.plan("absent")).isNull();
        assertThat(subscriptions.scheduleDowngrade(42, subscriptions.state(42), "start")).isFalse();
        assertThatThrownBy(()->subscriptions.upgrade(42,subscriptions.plan("plus")))
                .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
        db.update("UPDATE recap_sales SET paused=1");
        assertThatThrownBy(()->subscriptions.checkout(42,subscriptions.plan("start")))
                .isInstanceOf(com.tcleaner.ai.AiVault.Unavailable.class);
    }

    @Test
    void settledRefundIsAppliedOnceAndRemovesRecurringAccess() throws Exception {
        int end=activate();
        String payload=db.queryForObject("SELECT payload FROM recap_checkouts WHERE owner=42 AND purpose='subscription' AND first_charge='initial'",String.class);
        Update receipt=payment(payload,"initial",true,end);
        bot.handle(receipt); // duplicate delivery of the already persisted payment
        assertThat(passes.active(42)).isPresent();
        assertThat(bot.handle(refund(payload,"initial",100))).isTrue();
        assertThat(passes.active(42)).isEmpty();
        assertThat(bot.handle(refund(payload,"initial",100))).isTrue();
        assertThat(db.queryForObject("SELECT refunded FROM recap_orders WHERE charge='initial'",Integer.class)).isEqualTo(1);
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
        subscriptions.renewalCancelled(new RecapSubscriptions.RenewalCancellation(42, "initial"));
        assertThat(db.queryForObject("SELECT count(*) FROM recap_checkouts WHERE cancel_retry_at IS NOT NULL", Integer.class))
                .isZero();
        assertThat(passes.settle(42, payload, "XTR", 100, "late", end+2592000, true, false))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(subscriptions.state(42)).isNull();
    }

    @Test
    void refundAfterManualCancellationDoesNotRetryCancellation() {
        int end = activate();
        var payload = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        assertThat(passes.refundSubscription(42, payload, "XTR", 100, "initial")).isTrue();
        assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
        assertThat(passes.settle(42, payload, "XTR", 100, "late", end+2592000, true, false))
                .isEqualTo(RecapPasses.Settlement.REVIEW);
        assertThat(subscriptions.state(42)).isNull();
    }

    @Test
    void refundOfExpiredPeriodDoesNotRejectRenewalStillInTransit() {
        activate();
        var payload = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        int expired = db.queryForObject("SELECT unixepoch()-60", Integer.class);
        db.update("UPDATE recap_orders SET expires=? WHERE charge='initial'", expired);
        db.update("UPDATE recap_recurring SET expires=? WHERE charge='initial'", expired);
        assertThat(passes.refundSubscription(42, payload, "XTR", 100, "initial")).isTrue();
        assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
        assertThat(passes.settle(42, payload, "XTR", 100, "next", expired+2592000, true, false))
                .isEqualTo(RecapPasses.Settlement.APPLIED);
        assertThat(subscriptions.state(42).expires()).isEqualTo(expired+2592000);
    }

    @Test
    void refundOfEarlierPeriodDoesNotStopANewerRenewal() {
        int end = activate();
        var payload = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='initial'", String.class);
        assertThat(passes.recordSubscription(42, payload, "XTR", 100, "next", end+2592000, true, false)).isTrue();
        assertThat(passes.refundSubscription(42, payload, "XTR", 100, "initial")).isTrue();
        assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
        assertThat(subscriptions.state(42).expires()).isEqualTo(end+2592000);
        assertThat(passes.refundSubscription(42, payload, "XTR", 100, "next")).isTrue();
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
    }

    @Test
    void networkFailureWhileEditingSubscriptionLeavesStateUntouched() throws Exception {
        activate();
        doThrow(new TelegramApiException("offline")).when(client).execute(any(EditUserStarSubscription.class));
        assertThat(bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), true))).isTrue();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        verify(messenger).sendSensitive(eq(42L),anyString(),any());
    }

    @Test
    void nonPrivateReceiptAndUnrelatedUpdateCannotAlterEntitlements() throws Exception {
        int end=activate();
        String payload=db.queryForObject("SELECT payload FROM recap_checkouts WHERE owner=42 AND purpose='subscription' AND first_charge='initial'",String.class);
        Update group=payment(payload,"forged",true,end);
        group.getMessage().getChat().setType("group");
        assertThat(bot.handle(group)).isTrue();
        assertThat(bot.handle(json.readValue("{}",Update.class))).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM recap_orders WHERE charge='forged'",Integer.class)).isZero();
        assertThat(passes.active(42)).isPresent();
    }

    @Test
    void activePlanMenuRoutesEachPlanToTheCorrectAction() throws Exception {
        var plan=subscriptions.plan("pro");
        String payload=subscriptions.checkout(42,plan);
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",1000)).isTrue();
        int end=db.queryForObject("SELECT unixepoch()+2592000",Integer.class);
        assertThat(passes.recordSubscription(42,payload,"XTR",1000,"initial-pro",end,true,true)).isTrue();
        assertThat(bot.subscription(42,"ai:plans")).isTrue();
        var markup=ArgumentCaptor.forClass(org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.class);
        verify(messenger).trySendWithKeyboardOutcome(eq(42L),anyString(),markup.capture());
        var actions=markup.getValue().getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(button->button.getCallbackData()).toList();
        assertThat(actions).contains("ai:plan:downgrade:start","ai:plan:downgrade:plus",
                BotStars.renewalAction(subscriptions.state(42), true),"ai:plan:upgrade:max");
    }

    @Test
    void failedUpgradeInvoiceKeepsCurrentRenewal() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        doThrow(new TelegramApiException("offline")).when(client).execute(any(CreateInvoiceLink.class));
        bot.subscription(42,confirmation("upgrade:plus"));
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void resumingCurrentTierVoidsUnpaidUpgradesButCannotRaceApprovedPayment() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), true));
        String confirm = confirmation("upgrade:plus");
        bot.subscription(42,confirm);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), false));
        assertThat(passes.approveSubscription(42,invoice.getValue().getPayload(),"stale","XTR",300)).isFalse();
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), true));
        bot.subscription(42,confirm);
        bot.subscription(42,confirmation("upgrade:plus"));
        verify(client,times(2)).execute(invoice.capture());
        String current = invoice.getValue().getPayload();
        assertThat(passes.approveSubscription(42,current,"valid","XTR",300)).isTrue();
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), false));
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        var receipt = payment(current,"supplement",true,end+1296000);
        receipt.getMessage().getSuccessfulPayment().setTotalAmount(300);
        assertThat(bot.handle(receipt)).isTrue();
        assertThat(bot.handle(receipt)).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_orders WHERE charge='supplement'",Integer.class)).isOne();
    }

    @Test
    void failedDowngradeDoesNotLeavePhantomPlanAndResumeClearsPendingChange() throws Exception {
        String payload = subscriptions.checkout(42,subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",300)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000",Integer.class);
        assertThat(passes.recordSubscription(42,payload,"XTR",300,"plus",end,true,true)).isTrue();
        doReturn(false).doThrow(new TelegramApiException("offline")).doReturn(true)
                .when(client).execute(any(EditUserStarSubscription.class));
        String change = confirmation("downgrade:start");
        for (int i=0; i<2; i++) {
            bot.subscription(42,change);
            change = confirmation("downgrade:start");
            assertThat(subscriptions.state(42).pending()).isNull();
            assertThat(subscriptions.state(42).cancelled()).isFalse();
        }
        bot.subscription(42,change);
        assertThat(subscriptions.state(42).pending()).isEqualTo("start");
        bot.subscription(42,change);
        verify(client, times(3)).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), false));
        assertThat(subscriptions.state(42).pending()).isNull();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void expiredMenusAndUnrelatedActionsCannotStartBilling() throws Exception {
        assertThat(bot.subscription(42,"ai:profile")).isFalse();
        for (String action : java.util.List.of("sub:manage","sub:cancel","plan:missing",
                "plan:downgrade:start","plan:downgrade:confirm:start","plan:upgrade:missing",
                "plan:upgrade:confirm:missing","plan:upgrade:confirm:plus:1:0")) {
            assertThat(bot.subscription(42,"ai:"+action)).isTrue();
        }
        int end = activate();
        for (String suffix : java.util.List.of("plus","plus:2:"+end,"plus:1:0")) {
            assertThat(bot.subscription(42,"ai:plan:upgrade:confirm:"+suffix)).isTrue();
        }
        bot.subscription(42,BotStars.renewalAction(subscriptions.state(42), false));
        verifyNoInteractions(client);
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void cancellingOldContractWhileUpgradeSettlesLeavesTheNewContractActive() throws Exception {
        int end = activate();
        var upgrade = subscriptions.upgrade(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, upgrade, "upgrade", "XTR", 300)).isTrue();
        doAnswer(call -> {
            EditUserStarSubscription edit = call.getArgument(0);
            assertThat(edit.getTelegramPaymentChargeId()).isEqualTo("initial");
            assertThat(passes.recordSubscription(42, upgrade, "XTR", 300, "replacement",
                    end + 1_296_000, true, true)).isTrue();
            return true;
        }).when(client).execute(any(EditUserStarSubscription.class));

        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), true))).isTrue();
        assertThat(subscriptions.state(42).charge()).isEqualTo("replacement");
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
    }

    @Test
    void resumeWhileAnApprovedUpgradeSettlesSchedulesCancellationOfTheOldContract() throws Exception {
        int end = activate();
        assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        var upgrade = subscriptions.upgrade(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, upgrade, "upgrade", "XTR", 300)).isTrue();
        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), false))).isTrue();
        verify(client, never()).execute(any(EditUserStarSubscription.class));

        db.update("UPDATE recap_checkouts SET reserved_until=unixepoch()-1 WHERE payload=?", upgrade);
        doAnswer(call -> {
            EditUserStarSubscription edit = call.getArgument(0);
            assertThat(edit.getTelegramPaymentChargeId()).isEqualTo("initial");
            assertThat(passes.recordSubscription(42, upgrade, "XTR", 300, "replacement",
                    end + 1_296_000, true, true)).isTrue();
            return true;
        }).when(client).execute(any(EditUserStarSubscription.class));

        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), false))).isTrue();
        assertThat(subscriptions.state(42).charge()).isEqualTo("replacement");
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
    }

    @Test
    void resumeWhileALegacyUpgradeSettlesKeepsTheOriginalRenewalStopped() throws Exception {
        int end = activate();
        assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        var upgrade = legacyUpgrade("plus");
        doAnswer(call -> {
            assertThat(passes.recordUpgrade(42, upgrade, "XTR", 100, "legacy-upgrade")).isTrue();
            return true;
        }).when(client).execute(any(EditUserStarSubscription.class));

        assertThat(bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), false))).isTrue();
        var state = subscriptions.state(42);
        assertThat(state.plan()).isEqualTo("plus");
        assertThat(state.cancelled()).isTrue();
        assertThat(db.queryForObject("SELECT stop_after FROM recap_checkouts WHERE first_charge='initial'", Long.class))
                .isEqualTo((long) end);
        assertThat(subscriptions.claimRenewalCancellations())
                .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void downgradeAfterAnUpgradeDoesNotChangeTheNewContractsPendingPlan(boolean cancelled) throws Exception {
        String old = subscriptions.checkout(42, subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42, old, "initial", "XTR", 300)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+1296000", Integer.class);
        assertThat(passes.recordSubscription(42, old, "XTR", 300, "initial", end, true, true)).isTrue();
        String upgrade = subscriptions.upgrade(42, subscriptions.plan("pro"));
        assertThat(passes.approveSubscription(42, upgrade, "upgrade", "XTR", 1000)).isTrue();
        var oldState = subscriptions.state(42);
        doAnswer(call -> {
            EditUserStarSubscription edit = call.getArgument(0);
            assertThat(edit.getTelegramPaymentChargeId()).isEqualTo("initial");
            assertThat(passes.recordSubscription(42, upgrade, "XTR", 1000, "replacement",
                    end + 1_296_000, true, true)).isTrue();
            assertThat(subscriptions.scheduleDowngrade(42, oldState, "start")).isFalse();
            assertThat(subscriptions.scheduleDowngrade(42, subscriptions.state(42), "start")).isTrue();
            return cancelled;
        }).when(client).execute(any(EditUserStarSubscription.class));

        assertThat(bot.subscription(42, confirmation("downgrade:start"))).isTrue();
        var replacement = subscriptions.state(42);
        assertThat(replacement.charge()).isEqualTo("replacement");
        assertThat(replacement.pending()).isEqualTo("start");
        assertThat(replacement.cancelled()).isFalse();
        if (cancelled) {
            assertThat(subscriptions.claimRenewalCancellations()).isEmpty();
        } else {
            assertThat(subscriptions.claimRenewalCancellations())
                    .containsExactly(new RecapSubscriptions.RenewalCancellation(42, "initial"));
        }
    }

    @Test
    void paidUpgradeRetriesStoppingOldRenewal() throws Exception {
        int end = activate();
        doThrow(new TelegramApiException("offline")).doReturn(true)
                .when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,confirmation("upgrade:plus"));
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        String payload = db.queryForObject("SELECT payload FROM recap_checkouts WHERE replaces_charge IS NOT NULL",String.class);
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",300)).isTrue();
        assertThat(passes.recordSubscription(42,payload,"XTR",300,"upgrade",end+1296000,true,true)).isTrue();

        bot.cancelUpgradedRenewals();
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        bot.cancelUpgradedRenewals();
        verify(client,times(1)).execute(any(EditUserStarSubscription.class));
        db.update("UPDATE recap_checkouts SET cancel_retry_at=0 WHERE first_charge='initial'");
        bot.cancelUpgradedRenewals();
        bot.cancelUpgradedRenewals();
        verify(client,times(2)).execute(any(EditUserStarSubscription.class));
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void missingPayloadCannotAuthorizeOrSettleAnyOrder() throws Exception {
        var request = checkout("rs.test",100);
        request.getPreCheckoutQuery().setInvoicePayload(null);
        assertThat(bot.handle(request)).isTrue();
        var answer = ArgumentCaptor.forClass(AnswerPreCheckoutQuery.class);
        verify(client).execute(answer.capture());
        assertThat(answer.getValue().getOk()).isFalse();
        var receipt = payment("rs.test","invalid",true,1234);
        receipt.getMessage().getSuccessfulPayment().setInvoicePayload(null);
        assertThat(bot.handle(receipt)).isTrue();
        var reversal = refund("","invalid",100);
        assertThat(bot.handle(reversal)).isTrue();
        assertThat(subscriptions.state(42)).isNull();
        verify(messenger).executeInteractive(same(answer.getValue()), any(java.time.Duration.class));
        verifyNoMoreInteractions(messenger);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oldMenuCannotChangeReplacementContract(boolean cancelled) throws Exception {
        activate();
        if (cancelled) assertThat(subscriptions.setCancelled(42, "initial", true)).isTrue();
        bot.subscription(42, "ai:sub:manage");
        String action = renderedButton(cancelled ? "Включить автопродление" : "Отключить автопродление").getCallbackData();
        assertThat(action).startsWith(cancelled ? "ai:sub:resume" : "ai:sub:cancel").hasSizeLessThanOrEqualTo(64);

        db.update("UPDATE recap_recurring SET charge='replacement' WHERE owner=42");
        assertThat(bot.subscription(42, action)).isTrue();
        assertThat(bot.subscription(42, cancelled ? "ai:sub:resume" : "ai:sub:cancel")).isTrue();
        verify(client, never()).execute(any(EditUserStarSubscription.class));
        assertThat(subscriptions.state(42).cancelled()).isEqualTo(cancelled);
    }

    private String confirmation(String action) {
        assertThat(bot.subscription(42, "ai:plan:" + action)).isTrue();
        String callback = renderedButton("Подтвердить").getCallbackData();
        assertThat(callback.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSizeLessThanOrEqualTo(64);
        return callback;
    }

    private int activatePlus() throws Exception {
        String p = subscriptions.checkout(42, subscriptions.plan("plus"));
        int end = db.queryForObject("SELECT unixepoch()+1296000", Integer.class);
        assertThat(passes.approveSubscription(42, p, "approve", "XTR", 300)).isTrue();
        assertThat(passes.recordSubscription(42, p, "XTR", 300, "first", end, true, true)).isTrue();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        return end;
    }

    private void changeSubscription(String which, int end) {
        switch (which) {
            case "replacement" -> {
                String u = subscriptions.upgrade(42, subscriptions.plan("pro"));
                assertThat(passes.approveSubscription(42, u, "next", "XTR", 1000)).isTrue();
                assertThat(passes.recordSubscription(42, u, "XTR", 1000, "new", end + 1296000, true, true)).isTrue();
            }
            case "period" -> {
                String p = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='first'", String.class);
                assertThat(passes.recordSubscription(42, p, "XTR", 300, "second", end + 2592000, true, false)).isTrue();
            }
            case "revision" -> db.update("UPDATE recap_plans SET revision=revision+1, quota=quota+1");
            case "disabled" -> db.update("UPDATE recap_plans SET enabled=0 WHERE id IN ('start', 'pro')");
            case "expired" -> db.update("UPDATE recap_recurring SET expires=unixepoch()-1");
            case "sameEnd" -> {
                String p = db.queryForObject("SELECT payload FROM recap_checkouts WHERE first_charge='first'", String.class);
                assertThat(passes.refundSubscription(42, p, "XTR", 300, "first")).isTrue();
                String replacement = subscriptions.checkout(42, subscriptions.plan("plus"));
                assertThat(passes.approveSubscription(42, replacement, "again", "XTR", 300)).isTrue();
                assertThat(passes.recordSubscription(42, replacement, "XTR", 300, "other", end, true, true)).isTrue();
            }
            default -> throw new IllegalArgumentException(which);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"replacement", "period", "revision", "disabled", "expired", "sameEnd"})
    void staleDowngradeCannotStopRenewal(String scenario) throws Exception {
        int end = activatePlus();
        String action = confirmation("downgrade:start");
        changeSubscription(scenario, end);
        bot.subscription(42, action);
        verify(client, never()).execute(any(EditUserStarSubscription.class));
        assertThat(db.queryForObject("SELECT count(*) FROM recap_recurring WHERE pending_plan IS NOT NULL", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"period", "revision", "disabled", "expired", "sameEnd"})
    void staleUpgradeCannotCreateInvoice(String scenario) throws Exception {
        int end = activatePlus();
        String action = confirmation("upgrade:pro");
        changeSubscription(scenario, end);
        bot.subscription(42, action);
        verify(client, never()).execute(any(CreateInvoiceLink.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"replacement", "period", "expired", "sameEnd"})
    void staleRenewalActionsCannotEditSubscription(String scenario) throws Exception {
        int end = activatePlus();
        var state = subscriptions.state(42);
        changeSubscription(scenario, end);
        bot.subscription(42, BotStars.renewalAction(state, true));
        db.update("UPDATE recap_recurring SET cancelled=1");
        bot.subscription(42, BotStars.renewalAction(state, false));
        verify(client, never()).execute(any(EditUserStarSubscription.class));
    }

    @Test
    void downgradeReplayAfterResume() throws Exception {
        activatePlus();
        String action = confirmation("downgrade:start");
        bot.subscription(42, action);
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        bot.subscription(42, BotStars.renewalAction(subscriptions.state(42), false));
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        bot.subscription(42, action);
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void delayedRenewalDoesNotUndoConfirmedCancellation() throws Exception {
        int end = activatePlus();
        bot.subscription(42, confirmation("downgrade:start"));
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        changeSubscription("period", end);
        var renewed = subscriptions.state(42);
        assertThat(renewed.expires()).isEqualTo(end + 2592000L);
        assertThat(renewed.pending()).isEqualTo("start");
        assertThat(renewed.cancelled()).isTrue();
        bot.subscription(42, BotStars.renewalAction(renewed, false));
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(subscriptions.state(42).pending()).isNull();
    }

    @Test
    void renewalDuringDowngrade() throws Exception {
        int end = activatePlus();
        String action = confirmation("downgrade:start");
        doAnswer(call -> { changeSubscription("period", end); return true; }).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42, action);
        assertThat(subscriptions.state(42).expires()).isGreaterThan(end);
        assertThat(subscriptions.state(42).pending()).isEqualTo("start");
    }

    @Test
    void premiumOffersSupportWhenSalesArePausedOrAllPlansDisabled() {
        var keyboard = new BotKeyboards(new BotI18n(new BotI18nConfig().botMessageSource()));
        org.springframework.test.util.ReflectionTestUtils.setField(keyboard, "passes", passes);
        var session = new BotSessionRegistry().get(42);
        java.util.function.Supplier<String> action = () -> keyboard
                .premiumKeyboard(BotLanguage.RU, session, keyboard.recurringSalesOpen())
                .getKeyboard().getFirst().getFirst().getCallbackData();
        assertThat(action.get()).isEqualTo("ai:plans");
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(subscriptions.plans()).isEmpty();
        assertThat(action.get()).isEqualTo("billing:support");
        db.update("UPDATE recap_sales SET paused=0");
        db.update("UPDATE recap_plans SET enabled=0");
        assertThat(action.get()).isEqualTo("billing:support");
    }

    @Test
    void premiumButtonsFollowAvailableBillingMode() {
        var lang = BotLanguage.RU;
        var k = new BotKeyboards(new BotI18n(new BotI18nConfig().botMessageSource()));
        var session = new BotSessionRegistry().get(42);
        var access = mock(RecapPasses.class);
        org.springframework.test.util.ReflectionTestUtils.setField(k, "passes", access);
        java.util.function.Supplier<java.util.List<String>> menu = () -> k.mainMenuKeyboard(lang)
                .getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData).toList();
        java.util.function.Supplier<String> premium = () -> k
                .premiumKeyboard(lang, session, k.recurringSalesOpen())
                .getKeyboard().getFirst().getFirst().getCallbackData();
        assertThat(menu.get()).doesNotContain("ai:plans", "ai:pass");
        assertThat(premium.get()).isEqualTo("billing:support");

        when(access.enabled()).thenReturn(true);
        when(access.salesOpen()).thenReturn(true);
        assertThat(menu.get()).contains("ai:pass").doesNotContain("ai:plans");
        assertThat(premium.get()).isEqualTo("ai:pass");
        assertThat(k.settingsKeyboard(lang, false).getKeyboard().stream().flatMap(java.util.Collection::stream)
                .map(InlineKeyboardButton::getCallbackData)).contains("ai:pass");

        when(access.recurringEnabled()).thenReturn(true);
        when(access.recurringSalesOpen()).thenReturn(true);
        assertThat(menu.get()).contains("ai:plans").doesNotContain("ai:pass");
        assertThat(premium.get()).isEqualTo("ai:plans");
    }

    @Test
    void rangeNeedsAnActiveExportPrompt() {
        var k = new BotKeyboards(new BotI18n(new BotI18nConfig().botMessageSource()));
        var session = new BotSessionRegistry().get(42);
        for (var state : new UserSession.State[]{UserSession.State.IDLE, UserSession.State.AWAITING_TARGET}) {
            session.setState(state);
            assertThatThrownBy(() -> k.rangeKeyboard(BotLanguage.RU, session, true))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void onlyCurrentExportPanelCanBeReplacedOrReturnToDates() {
        var registry = new BotSessionRegistry();
        var session = registry.get(42);
        session.setState(UserSession.State.AWAITING_DATE_CHOICE);
        session.rememberPanel(99);
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "sessions", registry);
        assertThat(bot.backAction(42, 98, "fallback")).isEqualTo("fallback");
        assertThat(bot.backAction(42, 99, "fallback")).isEqualTo(session.bind(ExportBot.CB_BACK_TO_DATE_CHOICE));
        when(messenger.editMessage(eq(42L), eq(99), anyString(), any())).thenReturn(0, 99, 100, 101, 102);
        for (int expected : new int[]{99, 99, 100, 100}) {
            assertThat(bot.subscription(42, "ai:plans", 99)).isTrue();
            assertThat(session.panelId()).isEqualTo(expected);
        }
        session.setState(UserSession.State.IDLE);
        session.rememberPanel(100);
        assertThat(bot.backAction(42, 100, "fallback")).isEqualTo("fallback");
        org.springframework.test.util.ReflectionTestUtils.setField(bot, "sessions", null);
        assertThat(bot.support(42, "/terms", 99)).isTrue();
        assertThat(bot.subscription(42, "ai:sub:manage")).isTrue();
        verify(messenger).sendSensitive(eq(42L), anyString(), isNull());
    }

    @Test
    void premiumGiftIsIndependentOfRealRefundAndHasNoRefundableCharge() {
        db.update("INSERT INTO recap_grants VALUES('gift',42,unixepoch()+500,5,5,'plus',0,1)");
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id)
                VALUES ('a',42,100,100,1000,unixepoch(),3,'paid',unixepoch()+1000,'start')
                """);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(8);
        assertThat(db.queryForList("SELECT charge FROM recap_refundable",String.class)).containsExactly("paid");
        assertThat(passes.refundSubscription(42,"a","XTR",100,"paid")).isTrue();
        assertThat(passes.refundSubscription(42,"a","XTR",100,"paid")).isFalse();
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(5);
        assertThat(new ExportAccess(db).historyLocked(42)).isFalse();
        db.update("UPDATE recap_grants SET expires=unixepoch()");
        assertThat(passes.active(42)).isEmpty();
        assertThat(new ExportAccess(db).historyLocked(42)).isTrue();
    }

    @Test
    void refundErrorsAndNegativeResponsesKeepThePaidPeriodUntilTelegramConfirms() throws Exception {
        activate();
        approveRefund("initial");
        var badRequest = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        when(badRequest.getErrorCode()).thenReturn(400);
        when(badRequest.getApiResponse()).thenReturn("Bad Request: CHARGE_NOT_FOUND");
        var upstreamError = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        when(upstreamError.getErrorCode()).thenReturn(500);
        when(upstreamError.getApiResponse()).thenReturn("Bad Request: CHARGE_ALREADY_REFUNDED");
        when(client.execute(any(RefundStarPayment.class))).thenThrow(badRequest, upstreamError)
                .thenReturn(false, true);
        for (int attempt = 0; attempt < 3; attempt++) {
            bot.refundApprovedPayments();
            assertThat(passes.active(42)).isPresent();
            assertThat(db.queryForObject("SELECT refunded FROM recap_orders WHERE charge='initial'", Integer.class)).isZero();
            db.update("UPDATE recap_refund_approvals SET retry_after=0");
        }
        bot.refundApprovedPayments();
        assertThat(passes.active(42)).isEmpty();
        assertThat(db.queryForObject("SELECT refunded FROM recap_orders WHERE charge='initial'", Integer.class)).isOne();
    }

    @Test
    void timedHistoryDoesNotCreateAnAiPass() {
        db.update("INSERT INTO recap_grants VALUES('history',42,unixepoch()+1000,0,0,'plus',0,1)");
        assertThat(new ExportAccess(db).historyLocked(42)).isFalse();
        assertThat(passes.active(42)).isEmpty();
        db.update("INSERT INTO recap_grants VALUES('spent',42,unixepoch()+500,5,0,'plus',0,1)");
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo("grant:spent");
    }

    @Test
    void legacyPassKeepsItsOwnBalanceWhileAnIndependentGiftOpensHistory() {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES ('old',42,99,5,1024,unixepoch(),3,'legacy-payment',unixepoch()+500)
                """);
        db.update("INSERT INTO recap_grants VALUES('gift',42,unixepoch()+1000,7,7,'plus',0,1)");
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(3);
        assertThat(new ExportAccess(db).historyLocked(42)).isFalse();
        db.update("UPDATE recap_orders SET expires=unixepoch() WHERE id='old'");
        var gift = passes.active(42).orElseThrow();
        assertThat(gift.id()).isEqualTo("grant:gift");
        assertThat(gift.remaining()).isEqualTo(7);
    }
}
