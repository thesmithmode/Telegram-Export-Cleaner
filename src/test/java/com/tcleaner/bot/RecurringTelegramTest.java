package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.api.objects.Update;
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
        new ResourceDatabasePopulator(new ClassPathResource("db/changelog/recap-quota.sql"),
                new ClassPathResource("db/changelog/recap-recurring.sql")).execute(db.getDataSource());
        passes = new RecapPasses(db, RecapPassesTest.vault(db), mock(AiProviders.class), json, "",
                "fixture", "https://example.org/terms", "@example");
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42)).thenReturn(BotLanguage.RU);
        subscriptions = new RecapSubscriptions(db);
        messenger = mock(BotMessenger.class);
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

    @Test
    void recurringReceiptAndRenewalSurviveDuplicateTelegramEvents() throws Exception {
        assertThat(bot.subscription(42, "ai:plan:start")).isTrue();
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        var link = invoice.getValue();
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
        bot.handle(first);
        bot.handle(first);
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
    void stalePricesAndOverlappingOrUnrelatedCheckoutsAreRejected() {
        var start = subscriptions.plan("start");
        String payload = subscriptions.checkout(42, start);
        assertThat(passes.approveSubscription(43, payload, "wrong", "XTR", 100)).isFalse();
        assertThat(passes.approveSubscription(42, payload, "wrong", "USD", 100)).isFalse();
        assertThat(passes.approveSubscription(42, payload, "wrong", "XTR", 99)).isFalse();
        db.update("UPDATE recap_plans SET price=120,revision=revision+1 WHERE id='start'");
        assertThat(passes.approveSubscription(42, payload, "stale", "XTR", 100)).isFalse();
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
    void upgradeRequiresConsentAndCannotReactivateOldContract() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        assertThat(bot.subscription(42,"ai:plan:upgrade:plus")).isTrue();
        bot.subscription(42,"ai:plan:upgrade:confirm:plus:0:"+end);
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,"ai:plan:upgrade:confirm:plus:1:"+end);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        var link = invoice.getValue();
        assertThat(link.getSubscriptionPeriod()).isNull();
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        int amount = link.getPrices().getFirst().getAmount();
        assertThat(amount).isEqualTo(100);
        String payload = link.getPayload();
        assertThat(passes.approveSubscription(42,payload,"up","XTR",amount)).isTrue();
        assertThat(passes.recordUpgrade(42,payload,"XTR",amount,"supplement")).isTrue();
        assertThat(passes.recordUpgrade(42,payload,"XTR",amount,"repeat")).isFalse();
        assertThat(subscriptions.state(42).expires()).isEqualTo(end);
        assertThat(subscriptions.state(42).changedPlan()).isTrue();
        bot.subscription(42,"ai:sub:manage");
        bot.subscription(42,"ai:sub:resume");
        verify(client,times(1)).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,"ai:plan:downgrade:start");
        bot.subscription(42,"ai:plan:downgrade:confirm:start");
        assertThat(subscriptions.state(42).pending()).isEqualTo("start");
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
    }

    @Test
    void cancelAndResumePreserveBalanceAndExpiry() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,"ai:sub:manage");
        bot.subscription(42,"ai:sub:cancel");
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        bot.subscription(42,"ai:sub:manage");
        bot.subscription(42,"ai:sub:resume");
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(subscriptions.state(42).expires()).isEqualTo(end);
        assertThat(passes.active(42).orElseThrow().remaining()).isEqualTo(100);
    }

    @Test
    void refundingOlderUpgradePreservesLaterPlanAndRollsBackToOriginalTier() {
        activate();
        var plus = subscriptions.upgrade(42,subscriptions.plan("plus"));
        int amount = subscriptions.estimate(42,plus).amount();
        assertThat(passes.approveSubscription(42,plus,"up1","XTR",amount)).isTrue();
        assertThat(passes.recordUpgrade(42,plus,"XTR",amount,"charge1")).isTrue();
        var pro = subscriptions.upgrade(42,subscriptions.plan("pro"));
        int next = subscriptions.estimate(42,pro).amount();
        assertThat(passes.approveSubscription(42,pro,"up2","XTR",next)).isTrue();
        assertThat(passes.recordUpgrade(42,pro,"XTR",next,"charge2")).isTrue();
        assertThat(passes.refundSubscription(42,plus,"XTR",amount,"charge1")).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("pro");
        assertThat(passes.refundSubscription(42,pro,"XTR",next,"charge2")).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("start");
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
        assertThat(bot.subscription(42,"ai:sub:cancel")).isTrue();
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
        assertThat(subscriptions.scheduleDowngrade(42,"start")).isFalse();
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
    }

    @Test
    void networkFailureWhileEditingSubscriptionLeavesStateUntouched() throws Exception {
        activate();
        doThrow(new TelegramApiException("offline")).when(client).execute(any(EditUserStarSubscription.class));
        assertThat(bot.subscription(42,"ai:sub:cancel")).isTrue();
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
                "ai:sub:manage","ai:plan:upgrade:max");
    }

    @Test
    void failedUpgradeInvoiceKeepsCurrentRenewal() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        doThrow(new TelegramApiException("offline")).when(client).execute(any(CreateInvoiceLink.class));
        bot.subscription(42,"ai:plan:upgrade:confirm:plus:1:"+end);
        verify(client,never()).execute(any(EditUserStarSubscription.class));
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void resumingCurrentTierVoidsUnpaidUpgradesButCannotRaceApprovedPayment() throws Exception {
        int end = activate();
        doReturn(true).when(client).execute(any(EditUserStarSubscription.class));
        String confirm = "ai:plan:upgrade:confirm:plus:1:"+end;
        bot.subscription(42,confirm);
        var invoice = ArgumentCaptor.forClass(CreateInvoiceLink.class);
        verify(client).execute(invoice.capture());
        bot.subscription(42,"ai:sub:resume");
        assertThat(passes.approveSubscription(42,invoice.getValue().getPayload(),"stale","XTR",100)).isFalse();
        bot.subscription(42,confirm);
        verify(client,times(2)).execute(invoice.capture());
        String current = invoice.getValue().getPayload();
        assertThat(passes.approveSubscription(42,current,"valid","XTR",100)).isTrue();
        bot.subscription(42,"ai:sub:resume");
        assertThat(subscriptions.state(42).cancelled()).isTrue();
        var receipt = payment(current,"supplement",false,end);
        receipt.getMessage().getSuccessfulPayment().setIsRecurring(null);
        assertThat(bot.handle(receipt)).isTrue();
        assertThat(bot.handle(receipt)).isTrue();
        assertThat(subscriptions.state(42).plan()).isEqualTo("plus");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_adjustments",Integer.class)).isOne();
    }

    @Test
    void failedDowngradeDoesNotLeavePhantomPlanAndResumeClearsPendingChange() throws Exception {
        String payload = subscriptions.checkout(42,subscriptions.plan("plus"));
        assertThat(passes.approveSubscription(42,payload,"approved","XTR",300)).isTrue();
        int end = db.queryForObject("SELECT unixepoch()+2592000",Integer.class);
        assertThat(passes.recordSubscription(42,payload,"XTR",300,"plus",end,true,true)).isTrue();
        doReturn(false).doThrow(new TelegramApiException("offline")).doReturn(true)
                .when(client).execute(any(EditUserStarSubscription.class));
        String change = "ai:plan:downgrade:confirm:start";
        for (int i=0; i<2; i++) {
            bot.subscription(42,change);
            assertThat(subscriptions.state(42).pending()).isNull();
            assertThat(subscriptions.state(42).cancelled()).isFalse();
        }
        bot.subscription(42,change);
        assertThat(subscriptions.state(42).pending()).isEqualTo("start");
        bot.subscription(42,"ai:sub:resume");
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
        bot.subscription(42,"ai:sub:resume");
        verifyNoInteractions(client);
        assertThat(subscriptions.state(42).cancelled()).isFalse();
    }

    @Test
    void upgradeRejectedByTelegramVoidsDraft() throws Exception {
        int end = activate();
        doReturn(false).when(client).execute(any(EditUserStarSubscription.class));
        bot.subscription(42,"ai:plan:upgrade:confirm:plus:1:"+end);
        assertThat(subscriptions.state(42).cancelled()).isFalse();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recap_checkouts WHERE purpose='upgrade'",Integer.class)).isZero();
        verify(messenger,never()).trySendWithKeyboardOutcome(anyLong(),anyString(),any());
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
        verifyNoInteractions(messenger);
    }
}
