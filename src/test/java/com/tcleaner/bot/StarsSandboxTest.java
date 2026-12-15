package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.invoices.CreateInvoiceLink;
import org.telegram.telegrambots.meta.api.methods.payments.RefundStarPayment;
import org.telegram.telegrambots.meta.api.methods.updates.GetUpdates;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.payments.LabeledPrice;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class StarsSandboxTest {
    private final TelegramClient client = mock(TelegramClient.class);
    private final BotMessenger messenger = mock(BotMessenger.class);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sdkUsesOnlyTestEndpoint() {
        var paths = new ArrayList<String>();
        String token = "123:fixture";
        var http = StarsSandbox.transport(token).addInterceptor(chain -> {
            paths.add(chain.request().url().encodedPath());
            throw new IOException("offline");
        });
        var sdk = StarsSandbox.testClient(token, http);
        assertThatThrownBy(() -> sdk.execute(GetUpdates.builder().build())).hasRootCauseMessage("offline");
        assertThatThrownBy(() -> sdk.execute(CreateInvoiceLink.builder().title("Test").description("Plan")
                .payload("rs.test").providerToken("").currency("XTR").price(new LabeledPrice("start", 100))
                .subscriptionPeriod(2592000).build())).hasRootCauseMessage("offline");
        assertThatThrownBy(() -> sdk.execute(RefundStarPayment.builder().userId(42L)
                .telegramPaymentChargeId("receipt").build())).hasRootCauseMessage("offline");
        assertThatThrownBy(() -> http.build().newCall(new Request.Builder()
                .url("https://api.telegram.org/bot123:fixture/refundStarPayment").build()).execute())
                .hasMessageContaining("Only Telegram test API");
        assertThat(paths).extracting(path -> path.toLowerCase(java.util.Locale.ROOT)).containsExactly(
                "/bot123:fixture/test/getupdates", "/bot123:fixture/test/createinvoicelink",
                "/bot123:fixture/test/refundstarpayment");
    }

    private Update click(long sender, String action) throws Exception {
        return json.readValue("""
                {"update_id":1,"callback_query":{"id":"a","from":{"id":%d,"first_name":"T","is_bot":false},
                "message":{"message_id":12,"date":1,"chat":{"type":"private","id":42}},"data":"%s"}}
                """.formatted(sender, action), Update.class);
    }

    private Update checkout(long sender, String payload) throws Exception {
        return json.readValue("""
                {"update_id":2,"pre_checkout_query":{"id":"c%d","from":{"id":%d,"first_name":"T","is_bot":false},
                "currency":"XTR","total_amount":100,"invoice_payload":"%s"}}
                """.formatted(sender, sender, payload), Update.class);
    }

    @Test
    void lookupCannotBuyAndOtherUsersCannotPay(@TempDir Path temp) throws Exception {
        var db = RecapPassesTest.database(temp);
        var lookup = new StarsSandbox.Session(0, db, client, messenger);
        lookup.handle(click(42, "ai:plan:start"));
        lookup.handle(json.readValue("""
                {"update_id":4,"message":{"message_id":1,"date":1,"chat":{"type":"private","id":42},"text":"/id"}}
                """, Update.class));
        verify(messenger).sendSensitive(42L, "Тестовый ID 42", null);
        var session = new StarsSandbox.Session(42, db, client, messenger);
        session.handle(click(43, "ai:plan:start"));
        verify(client, never()).execute(any(CreateInvoiceLink.class));
        session.handle(checkout(43, "rs.test"));
        var result = ArgumentCaptor.forClass(AnswerPreCheckoutQuery.class);
        verify(client).execute(result.capture());
        assertThat(result.getValue().getOk()).isFalse();
    }

    @Test
    void paymentUnlocksHistoryAndRefundRequiresOwnerConfirmation(@TempDir Path temp) throws Exception {
        var db = RecapPassesTest.database(temp);
        var session = new StarsSandbox.Session(42, db, client, messenger);
        doReturn("https://t.me/$fixture").when(client).execute(any(CreateInvoiceLink.class));
        doReturn(true).when(client).execute(any(RefundStarPayment.class));
        session.handle(click(42, "ai:plan:start"));
        String payload = db.queryForObject("SELECT payload FROM recap_checkouts", String.class);
        session.handle(checkout(42, payload));
        session.handle(json.readValue("""
                {"update_id":3,"message":{"message_id":1,"date":1,"chat":{"type":"private","id":42},
                "successful_payment":{"currency":"XTR","total_amount":100,"invoice_payload":"%s",
                "telegram_payment_charge_id":"receipt","provider_payment_charge_id":"","is_recurring":true,
                "is_first_recurring":true,"subscription_expiration_date":%d}}}
                """.formatted(payload, Instant.now().getEpochSecond() + 2592000), Update.class));
        assertThat(new ExportAccess(db).historyLocked(42)).isFalse();
        verify(messenger).sendSensitive(eq(42L), contains("Баллы 100"), any());
        session.handle(click(42, "billing:refund"));
        var markup = ArgumentCaptor.forClass(InlineKeyboardMarkup.class);
        verify(messenger).sendSensitive(eq(42L), contains("Вернуть последний"), markup.capture());
        String key = markup.getValue().getKeyboard().getFirst().getFirst().getCallbackData();
        session.handle(click(43, key));
        session.handle(click(42, "test:refund:expired"));
        verify(client, never()).execute(any(RefundStarPayment.class));
        session.handle(click(42, key));
        session.handle(click(42, key));
        verify(client).execute(any(RefundStarPayment.class));
        assertThat(new ExportAccess(db).historyLocked(42)).isTrue();
        verify(messenger).sendSensitive(eq(42L), contains("Баллы 0"), any());
    }
}
