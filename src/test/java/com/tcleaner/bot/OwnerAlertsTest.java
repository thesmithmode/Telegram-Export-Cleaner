package com.tcleaner.bot;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.generics.TelegramClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OwnerAlertsTest {
    private final TelegramClient client = mock(TelegramClient.class);
    private BotMessenger messenger;
    private JdbcTemplate db;
    private OwnerAlerts alerts;

    private static org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException rejected(int code, Integer delay) {
        var exception = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        var parameters = mock(org.telegram.telegrambots.meta.api.objects.ResponseParameters.class);
        when(exception.getErrorCode()).thenReturn(code);
        when(exception.getParameters()).thenReturn(parameters);
        when(parameters.getRetryAfter()).thenReturn(delay);
        return exception;
    }

    @Test
    void rateLimitWithoutUsableDelayNeverSchedulesAnotherSend() throws Exception {
        var noParameters = mock(org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException.class);
        when(noParameters.getErrorCode()).thenReturn(429);
        for (var failure : new Exception[]{noParameters, rejected(429, 0), rejected(429, -1), rejected(400, 1)}) {
            reset(client);
            when(client.execute(any(SendMessage.class))).thenThrow(failure);
            alerts.failed(7, OwnerAlerts.Fault.EXPORT);
            alerts.flush();
            alerts.flush(java.time.Instant.MAX);
            verify(client).execute(any(SendMessage.class));
        }
    }

    @Test
    void groupedFailuresHaveNoSingleUserLinkAndEscapedNamesCannotInjectHtml() throws Exception {
        db.update("UPDATE bot_users SET username='<b>&buyer' WHERE bot_user_id=7");
        alerts.failed(7, OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(7, OwnerAlerts.Fault.NETWORK);
        alerts.failed(8, OwnerAlerts.Fault.NETWORK);
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client, times(2)).execute(messages.capture());
        assertThat(messages.getAllValues()).anySatisfy(message -> {
            assertThat(message.getText()).contains("&lt;b&gt;&amp;buyer");
            assertThat(message.getReplyMarkup()).isNotNull();
        });
        assertThat(messages.getAllValues()).anySatisfy(message -> {
            assertThat(message.getText()).contains("пользователей — 2");
            assertThat(message.getReplyMarkup()).isNull();
        });
    }

    @Test
    void retriesExplicitRateLimitOnlyOnceAfterDelay() throws Exception {
        var first = rejected(429, 1);
        var second = rejected(429, 1);
        when(client.execute(any(SendMessage.class))).thenThrow(first, second);
        alerts.failed(7, OwnerAlerts.Fault.PAYMENT);
        alerts.flush();
        alerts.flush(java.time.Instant.EPOCH);
        verify(client, times(1)).execute(any(SendMessage.class));
        alerts.flush(java.time.Instant.MAX);
        alerts.flush(java.time.Instant.MAX);
        verify(client, times(2)).execute(any(SendMessage.class));
    }

    @Test
    void retriesTransientServerFailureOnceThroughSharedMessenger() throws Exception {
        var serverError = rejected(503, null);
        when(client.execute(any(SendMessage.class)))
                .thenThrow(serverError).thenReturn(new org.telegram.telegrambots.meta.api.objects.message.Message());
        alerts.failed(7, OwnerAlerts.Fault.PAYMENT);
        alerts.flush();
        alerts.flush(java.time.Instant.MAX);
        verify(client, times(2)).execute(any(SendMessage.class));
    }

    @Test
    void neverRetriesAmbiguousOrUnboundedFailures() throws Exception {
        for (Exception failure : new Exception[]{rejected(429, null), rejected(429, 61)}) {
            reset(client);
            when(client.execute(any(SendMessage.class))).thenThrow(failure);
            alerts.failed(7, OwnerAlerts.Fault.PAYMENT);
            alerts.flush();
            alerts.flush(java.time.Instant.MAX);
            verify(client, times(1)).execute(any(SendMessage.class));
        }
        for (Exception failure : new Exception[]{
                new org.telegram.telegrambots.meta.exceptions.TelegramApiException("timeout"),
                new IllegalStateException("network")}) {
            reset(client);
            when(client.execute(any(SendMessage.class))).thenThrow(failure);
            alerts.failed(7, OwnerAlerts.Fault.PAYMENT);
            alerts.flush();
            alerts.flush(java.time.Instant.MAX);
            verify(client, times(2)).execute(any(SendMessage.class));
        }
    }

    @Test
    void retriesTheSamePaymentNotificationWithoutRequeryingTheOrder() throws Exception {
        var limited = rejected(429, 1);
        when(client.execute(any(SendMessage.class))).thenThrow(limited).thenReturn(null);
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,
                  expires,plan_id,contract_charge,admin_ref)
                VALUES('paid',7,99,320,500,1,18,'paid',1800000000,'pro','paid','paid')
                """);
        alerts.paid(7, "paid");
        verifyNoInteractions(client);
        alerts.flush();
        db.update("DELETE FROM recap_orders WHERE id='paid'");
        alerts.flush(java.time.Instant.MAX);
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client, times(2)).execute(messages.capture());
        assertThat(messages.getAllValues().get(0).getText()).contains("99 Stars");
        assertThat(messages.getAllValues().get(1)).isSameAs(messages.getAllValues().get(0));
    }

    @BeforeEach
    void init(@TempDir Path temp) {
        db = RecapPassesTest.database(temp);
        db.execute("CREATE TABLE bot_users(bot_user_id INTEGER PRIMARY KEY,username TEXT)");
        db.update("INSERT INTO bot_users VALUES(7,'buyer')");
        messenger = new BotMessenger(client, "synthetic");
        alerts = new OwnerAlerts(messenger, db, 42, "https://panel.example/dashboard/mini-app");
    }

    @Test
    void individualReceiptsUseActualCreditedQuota() throws Exception {
        for (String id : new String[]{"p1","p2","p3"}) {
            db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,
                    expires,plan_id,contract_charge,admin_ref)
                VALUES(?,7,99,320,500,1,18,?,1800000000,'pro',?,?)
                """, id,id,id.equals("p2")?"p1":id,id);
            alerts.paid(7,id);
            alerts.paid(7,id);
        }
        alerts.paid(8,"p1");
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client,times(3)).execute(messages.capture());
        var sent = messages.getAllValues();
        assertThat(sent.getFirst().getText()).contains("@buyer","320 токенов","99 Stars","Первая покупка");
        assertThat(sent.getFirst().getReplyMarkup().toString()).contains("https://panel.example/dashboard/user/7");
        assertThat(sent.get(1).getText()).contains("Автопродление");
        assertThat(sent.getLast().getText()).contains("Повторная покупка");
    }

    @Test
    void groupsByCauseCountsUsersAndNeverForwardsRawErrors() throws Exception {
        alerts.failed(7,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(7,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(8,OwnerAlerts.Fault.TIMEOUT);
        alerts.failed(7,OwnerAlerts.Fault.OVERLOAD);
        for (var error : new String[]{"private_chat_forbidden","CHANNEL_PRIVATE","PRIVATE_CHAT_FORBIDDEN",
                "PRIVATE CHAT SECRET","PUBLIC_CHAT_REQUIRED"}) alerts.exportFailed(7L,error);
        alerts.flush();
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client,times(2)).execute(messages.capture());
        assertThat(messages.getAllValues()).allSatisfy(m -> {
            assertThat(m.getChatId()).isEqualTo("42");
            assertThat(m.getText()).doesNotContain("SECRET").contains("Токены не списаны");
        });
        assertThat(messages.getAllValues()).anySatisfy(m -> assertThat(m.getText()).contains("пользователей — 2"));
    }

    @Test
    void disabledAndFailingTransportDoNotRedirectOrRecurse() throws Exception {
        var disabled = new OwnerAlerts(messenger,db,0,"");
        disabled.failed(7,OwnerAlerts.Fault.PAYMENT);
        disabled.paid(7,"unknown");
        disabled.flush();
        verifyNoInteractions(client);
        when(client.execute(any(SendMessage.class))).thenThrow(new IllegalStateException());
        alerts.exportFailed(7L,"Failed to deliver export");
        alerts.flush();
        alerts.flush();
        verify(client).execute(any(SendMessage.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void unconfirmedSendIsLoggedWithoutRetry(boolean rejected) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OwnerAlerts.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            if (rejected) when(client.execute(any(SendMessage.class))).thenThrow(new IllegalStateException("SECRET"));
            alerts.failed(7, OwnerAlerts.Fault.PAYMENT);
            alerts.flush();
            alerts.flush();
            verify(client).execute(any(SendMessage.class));
            assertThat(logs.list).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("Owner notification unavailable",
                        rejected ? "IllegalStateException" : "empty Telegram response").doesNotContain("SECRET");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }
    @Test void dispatchDoesNotOverlapAndDrainsQueuedReceipts() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(client.execute(any(SendMessage.class))).thenAnswer(call -> {
            entered.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        });
        alerts.dispatch();
        alerts.failed(7, OwnerAlerts.Fault.NETWORK);
        alerts.dispatch();
        try {
            assertThat(entered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            alerts.failed(8, OwnerAlerts.Fault.PAYMENT);
            alerts.dispatch();
            verify(client, times(1)).execute(any(SendMessage.class));
        } finally { release.countDown(); }
        verify(client, timeout(3000)).execute(any(SendMessage.class));
        var sending = (java.util.concurrent.atomic.AtomicBoolean) org.springframework.test.util.ReflectionTestUtils.getField(alerts, "sending");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (sending.get() && System.nanoTime() < deadline) Thread.onSpinWait();
        assertThat(sending.get()).isFalse();
        alerts.dispatch();
        verify(client, timeout(3000).times(2)).execute(any(SendMessage.class));
    }
    @Test void ignoresNullsAndMapsTechnicalFailuresWithActivePlan() throws Exception {
        db.update("INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id,contract_charge,admin_ref) VALUES('active',7,99,320,500,1,18,'active',4102444800,'pro','active','active')");
        alerts.paid(7, null);
        alerts.paid(7, "missing");
        alerts.failed(0, OwnerAlerts.Fault.PAYMENT);
        alerts.exportFailed(null, "Export failed");
        alerts.exportFailed(7L, null);
        for (String code : new String[]{"Export timed out", "Export failed", "SESSION_INVALID", "Failed to deliver export", "Telegram did not confirm the empty subscription notification"}) alerts.exportFailed(7L, code);
        alerts.flush();
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client, times(3)).execute(messages.capture());
        assertThat(messages.getAllValues()).allSatisfy(m -> assertThat(m.getText()).contains("@buyer", "pro"));
    }
    @Test void unsafeAndMalformedUrlsDoNotProduceLinksOrEscapeFailures() throws Exception {
        for (String url : new String[]{null, "http://panel.example", "https://localhost/", "https://", "https://bad host"}) {
            var candidate = new OwnerAlerts(messenger, db, 42, url);
            candidate.failed(8, OwnerAlerts.Fault.PAYMENT);
            candidate.flush();
        }
        var messages = ArgumentCaptor.forClass(SendMessage.class);
        verify(client, times(5)).execute(messages.capture());
        assertThat(messages.getAllValues()).allSatisfy(m -> {
            assertThat(m.getReplyMarkup().toString()).contains("contact:write:8").doesNotContain("http");
            assertThat(m.getText()).doesNotContain("&mdash;");
        });
    }

    @Test void receiptOnlyDispatchHandlesBlankUsername() throws Exception {
        db.update("UPDATE bot_users SET username=' ' WHERE bot_user_id=7");
        db.update("INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,plan_id,contract_charge,admin_ref) VALUES('receipt',7,99,320,500,1,18,'receipt',1800000000,'pro','receipt','receipt')");
        alerts.paid(7, "receipt");
        alerts.dispatch();
        var message = ArgumentCaptor.forClass(SendMessage.class);
        verify(client, timeout(3000)).execute(message.capture());
        assertThat(message.getValue().getText()).contains("🆔 7").doesNotContain("👤 @");
    }

}
