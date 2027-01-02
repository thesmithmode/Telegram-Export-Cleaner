package com.tcleaner.dashboard.service;

import com.tcleaner.bot.SupportMessages;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.FeedbackFixture;
import com.tcleaner.dashboard.service.FeedbackService.Notification;
import com.tcleaner.dashboard.service.FeedbackService.Rejected;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.tcleaner.dashboard.service.FeedbackService.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DashboardHttpTest
@Import(FeedbackFixture.OfflineTelegram.class)
class FeedbackServiceTest extends FeedbackFixture {
    private Notification prepare(long sender, String text) {
        var result = feedback.prepare(sender, text, null);
        assertThat(result).isInstanceOf(Notification.class);
        return (Notification) result;
    }

    @Test
    void archivesTrimmedMessageAndAddressesBothModerationActionsToTheSender() {
        var notification = prepare(42, "  Привет!  ");
        assertThat(notification.recipient()).isEqualTo(999);
        assertThat(notification.text()).contains("@alice", "ID: 42", "Alice Doe").endsWith("Привет!");
        var rows = notification.keyboard().getKeyboard();
        assertThat(rows).hasSize(3);
        assertThat(rows.getFirst().getFirst().getCallbackData()).isEqualTo("billing:reply:42");
        assertThat(rows.get(1).getFirst().getCallbackData()).isEqualTo("feedback:block:42");
        assertThat(rows.getLast().getFirst().getCallbackData()).isEqualTo("feedback:unblock:42");
        assertThat(history.history(42, Long.MAX_VALUE)).singleElement().satisfies(entry -> {
            assertThat(entry.text()).isEqualTo("Привет!");
            assertThat(entry.source()).isEqualTo("user");
            assertThat(entry.status()).isEqualTo("RECEIVED");
        });
        assertThat(history.history(999, Long.MAX_VALUE)).isEmpty();
    }

    @Test
    void archiveFailureWithholdsNotificationAndReleasesReservation() {
        db.execute("ALTER TABLE support_messages RENAME TO unavailable_history");
        try {
            assertThat(feedback.prepare(42, "hello", null)).isEqualTo(new Rejected(SEND_FAILED));
            assertThat(limiter.get(42L)).isNull();
        } finally {
            db.execute("ALTER TABLE unavailable_history RENAME TO support_messages");
        }
        assertThat(prepare(42, "retry").text()).endsWith("retry");
        assertThat(history.history(42, Long.MAX_VALUE)).extracting(SupportMessages.Entry::text)
                .containsExactly("retry");
    }

    @Test
    void moderationUsesTheRecipientsLanguageNotTheSenders() {
        saveUser(42, null, "Alice", "ru");
        saveUser(999, "owner", "Owner", "es");
        var notification = prepare(42, "fixture");
        assertThat(notification.text()).contains("📨 Comentario", "(sin nombre de usuario)", "fixture");
        var rows = notification.keyboard().getKeyboard();
        assertThat(rows.get(1).getFirst().getText()).isEqualTo("🚫 Bloquear comentarios");
        assertThat(rows.getLast().getFirst().getText()).isEqualTo("✅ Permitir comentarios");
    }

    @Test
    void adminLanguageLookupFailureReleasesReservation() {
        var sender = users.findById(42L).orElseThrow();
        db.execute("ALTER TABLE bot_users RENAME TO unavailable_users");
        try {
            assertThatThrownBy(() -> feedback.reserve(42, sender, "hello", null))
                    .isInstanceOf(DataAccessException.class);
            assertThat(limiter.get(42L)).isNull();
            assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        } finally {
            db.execute("ALTER TABLE unavailable_users RENAME TO bot_users");
        }
        assertThat(prepare(42, "retry").text()).endsWith("retry");
    }

    @Test
    void blankAndAbsentIdentityFieldsCannotMisrepresentSender() {
        saveUser(42, "   ", "  ", "en");
        assertThat(prepare(42, "  hello  ").text())
                .contains("(no username) (ID: 42)", "Name: —").endsWith("hello");
        saveUser(43, null, "Alice", "en");
        assertThat(prepare(43, "hi").text()).contains("(no username) (ID: 43)", "Name: Alice");
        assertThat(users.findById(44L)).isEmpty();
        assertThat(prepare(44, "unregistered").text())
                .contains("(no username) (ID: 44)", "Name: —").endsWith("unregistered");
    }

    @Test
    void confirmedDeliveryHoldsOnlyTheSendersSlotForFiveMinutes() {
        var expiry = limiter.getNativeCache().policy().expireAfterWrite().orElseThrow();
        assertThat(expiry.getExpiresAfter(TimeUnit.SECONDS)).isEqualTo(300);
        var first = prepare(42, "first");
        assertThat(feedback.complete(first, true)).isEqualTo(SENT);
        assertThat(feedback.submit(42, "again")).isEqualTo(RATE_LIMITED);
        assertThat(history.history(42, Long.MAX_VALUE)).hasSize(1);
        assertThat(prepare(43, "independent").text()).endsWith("independent");
        try {
            expiry.setExpiresAfter(Duration.ZERO);
            limiter.getNativeCache().cleanUp();
        } finally {
            expiry.setExpiresAfter(Duration.ofMinutes(5));
        }
        assertThat(prepare(42, "next").text()).endsWith("next");
    }

    @Test
    void refusedConnectionAllowsImmediateRetryAndPreservesTheArchive() {
        assertThat(feedback.submit(42, "first")).isEqualTo(SEND_FAILED);
        assertThat(limiter.get(42L)).isNull();
        var retry = prepare(42, "second");
        assertThat(feedback.complete(retry, true)).isEqualTo(SENT);
        assertThat(history.history(42, Long.MAX_VALUE)).extracting(SupportMessages.Entry::text)
                .containsExactly("second", "first");
    }

    @Test
    void disabledBotDoesNotReserveQuotaOrArchiveAnything() {
        var offline = new FeedbackService(null, users, caches, i18n, 999);
        assertThat(offline.submit(42, "fixture")).isEqualTo(SEND_FAILED);
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        assertThat(prepare(42, "retry").text()).endsWith("retry");
    }

    @Test
    void nullMessageAndAdminSelfFeedbackNeverReserveOrArchive() {
        assertThatThrownBy(() -> feedback.submit(42, null)).isInstanceOf(NullPointerException.class)
                .hasMessage("rawMessage");
        assertThat(feedback.submit(999, "self")).isEqualTo(FORBIDDEN);
        for (long id : new long[]{42, 999}) {
            assertThat(limiter.get(id)).isNull();
            assertThat(history.history(id, Long.MAX_VALUE)).isEmpty();
        }
    }

    @Test
    void moderationRequiresConfiguredAdminPrivateChatAndExistingTarget() {
        var unconfigured = new FeedbackService(null, users, caches, i18n, 0);
        assertThat(unconfigured.moderate(0, 0, 42, true)).isFalse();
        assertThat(feedback.moderate(42, 42, 42, true)).isFalse();
        assertThat(feedback.moderate(999, -100, 42, true)).isFalse();
        for (long id : new long[]{-1, 0, 999, 12345}) {
            assertThat(feedback.moderate(999, 999, id, true)).isFalse();
        }
        assertThat(users.findById(42L).orElseThrow().isFeedbackBlocked()).isFalse();
        assertThat(feedback.moderate(999, 999, 42, true)).isTrue();
        assertThat(users.findById(42L).orElseThrow().isFeedbackBlocked()).isTrue();
        assertThat(feedback.submit(42, "spam")).isEqualTo(BLOCKED);
        assertThat(limiter.get(42L)).isNull();
        assertThat(history.history(42, Long.MAX_VALUE)).isEmpty();
        assertThat(feedback.moderate(999, 999, 42, false)).isTrue();
        assertThat(prepare(42, "allowed").text()).endsWith("allowed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"billing:support", "billing:refund", "billing:help"})
    void moderationDoesNotCutOffPaymentSupport(String action) {
        assertThat(feedback.moderate(999, 999, 42, true)).isTrue();
        var topic = feedback.billingTopic(42, action);
        var notification = (Notification) feedback.prepare(42, "order", topic);
        assertThat(notification.recipient()).isEqualTo(999);
        assertThat(notification.text()).startsWith("/paysupport · ").endsWith("order");
        assertThat(notification.keyboard().getKeyboard()).singleElement().satisfies(row ->
                assertThat(row.getFirst().getCallbackData()).isEqualTo("billing:reply:42"));
    }

    @Test
    void billingRepliesRequireAnAdminAndADifferentValidRecipient() {
        for (String action : new String[]{"billing:reply:0", "billing:reply:-1", "billing:reply:999",
                "billing:reply:xx", "billing:unsupported"}) {
            assertThat(feedback.submitBilling(999, action, "reply")).isEqualTo(FORBIDDEN);
        }
        assertThat(feedback.submitBilling(42, "billing:reply:7", "reply")).isEqualTo(FORBIDDEN);
        var disabled = new FeedbackService(null, users, caches, i18n, 0);
        assertThat(disabled.billingTopic(0, "billing:reply:42")).isNull();
    }

    @Test
    void billingReplyRequiresConfirmedDelivery() {
        var offline = new FeedbackService(null, users, caches, i18n, 999);
        assertThat(offline.submitBilling(999, "billing:reply:42", "reply")).isEqualTo(SEND_FAILED);
        assertThat(feedback.submitBilling(999, "billing:reply:42", "reply")).isEqualTo(SEND_FAILED);
        assertThat(FeedbackService.deliveryResult(true)).isEqualTo(SENT);
        assertThat(FeedbackService.deliveryResult(false)).isEqualTo(SEND_FAILED);
    }
}
