package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RecapRemindersTest {
    private static final Instant NOW = Instant.parse("2026-03-31T23:59:17Z");
    private final RecapPasses passes = mock(RecapPasses.class);
    private final BotMessenger messenger = mock(BotMessenger.class);
    private final BotUserUpserter users = mock(BotUserUpserter.class);
    private final BotI18n i18n = new BotI18n(new BotI18nConfig().botMessageSource());
    private JdbcTemplate db;

    @BeforeEach
    void prepare(@TempDir Path folder) {
        db = RecapPassesTest.database(folder);
        when(passes.enabled()).thenReturn(true);
        when(users.resolveLanguage(anyLong())).thenReturn(BotLanguage.RU);
        when(messenger.trySendWithKeyboardOutcome(anyLong(), anyString(), any()))
                .thenReturn(BotMessenger.SendOutcome.DELIVERED);
    }

    private RecapReminders worker(long offset) {
        return new RecapReminders(db, passes, users, messenger, i18n,
                Clock.fixed(NOW.plusSeconds(offset), ZoneOffset.ofHours(-5)));
    }

    private void order(long owner, int secondsLeft) {
        db.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires)
                VALUES(?,?,25,10,1024,?,0,?,?)
                """, "id-" + owner, owner, NOW.getEpochSecond() - 2_500_000, "charge-" + owner,
                NOW.getEpochSecond() + secondsLeft);
    }

    private long marker(long owner) {
        return db.queryForObject("SELECT reminder FROM recap_orders WHERE owner=?", Long.class, owner);
    }

    @Test
    void oldCreditsGetAnExpiryReminderEvenWithANewerSubscription() {
        when(passes.recurringEnabled()).thenReturn(true);
        order(42, 1000);
        order(43, 500000);
        db.update("UPDATE recap_orders SET owner=42,plan_id='plus' WHERE owner=43");
        db.update("UPDATE recap_orders SET remaining=40,plan_id='start',contract_charge='old' WHERE id='id-42'");
        db.update("""
                INSERT INTO recap_checkouts(payload,owner,plan_id,price,quota,revision,first_charge,stop_after)
                VALUES('p',42,'start',100,100,1,'old',1)
                """);
        worker(0).sendNext();
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), contains("40 токенов"), any());
    }

    @Test
    void renewalReminderIsSentThreeDaysBeforeExpiryWithoutPromisingCancellation() {
        when(passes.recurringEnabled()).thenReturn(true);
        order(42, 259200);
        db.update("UPDATE recap_orders SET plan_id='plus'");
        worker(-1).sendNext();
        verifyNoInteractions(messenger);
        worker(0).sendNext();
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), contains("plus"), any());
        assertThat(marker(42)).isOne();
    }

    @Test
    void retiredProOpensTheCatalogWithoutCreatingAnInvoice() {
        when(passes.recurringEnabled()).thenReturn(true);
        db.update("""
                INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan)
                VALUES(42,'max','charge',?,1,'pro')
                """, NOW.getEpochSecond());
        worker(0).sendNext();
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), contains("Pro"),
                argThat(menu -> "ai:plans".equals(menu.getKeyboard().getFirst().getFirst().getCallbackData())));
    }

    @Test
    void changedPriceNeedsNewConsentAtExpiryAndRetriesOnlyUndeliveredNotice() {
        when(passes.recurringEnabled()).thenReturn(true);
        db.update("""
                INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan)
                VALUES(42,'plus','charge',?,1,'start')
                """, NOW.getEpochSecond());
        when(messenger.trySendWithKeyboardOutcome(anyLong(), anyString(), any()))
                .thenReturn(BotMessenger.SendOutcome.RETRYABLE_FAILURE, BotMessenger.SendOutcome.DELIVERED);
        worker(-1).sendNext();
        verifyNoInteractions(messenger);
        worker(0).sendNext();
        worker(1).sendNext();
        worker(900).sendNext();
        worker(1800).sendNext();
        verify(messenger, times(2)).trySendWithKeyboardOutcome(eq(42L), contains("start"),
                argThat(m -> "ai:plan:start".equals(m.getKeyboard().getFirst().getFirst().getCallbackData())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"price", "quota", "paused", "alreadyPaid"})
    void staleDowngradeInvitationCannotMisquoteOrInviteAnAlreadyPaidUser(String change) {
        when(passes.recurringEnabled()).thenReturn(true);
        db.update("""
                INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan)
                VALUES(42,'plus','charge',?,1,'start')
                """, NOW.getEpochSecond());
        when(users.resolveLanguage(42L)).thenAnswer(call -> {
            switch (change) {
                case "price" -> db.update("UPDATE recap_plans SET price=127 WHERE id='start'");
                case "quota" -> db.update("INSERT INTO recap_overrides VALUES(42,'start',63)");
                case "paused" -> db.update("UPDATE recap_sales SET paused=1 WHERE id=1");
                case "alreadyPaid" -> order(42, 8 * 86_400);
            }
            return BotLanguage.EN;
        }).thenReturn(BotLanguage.EN);
        worker(0).sendNext();
        verifyNoInteractions(messenger);
        assertThat(db.queryForObject("SELECT notice_after FROM recap_recurring WHERE owner=42", Long.class)).isZero();
        worker(1).sendNext();
        if (change.equals("price") || change.equals("quota")) {
            var plan = new RecapSubscriptions(db).plan(42L, "start");
            verify(messenger).trySendWithKeyboardOutcome(eq(42L),
                    eq(i18n.msg(BotLanguage.EN, "bot.ai.sub_invoice", "start", plan.offeredQuota())),
                    argThat(k -> k.getKeyboard().getFirst().getFirst().getText().equals(
                            i18n.msg(BotLanguage.EN, "bot.ai.sub_pay", plan.price()))));
        } else verifyNoInteractions(messenger);
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void invitationMatchesThePersonalQuotaOfferedAtCheckout(BotLanguage language) {
        when(passes.recurringEnabled()).thenReturn(true);
        when(users.resolveLanguage(42L)).thenReturn(language);
        db.update("""
                INSERT INTO recap_recurring(owner,plan_id,charge,expires,cancelled,pending_plan)
                VALUES(42,'plus','charge',?,1,'start')
                """, NOW.getEpochSecond());
        db.update("INSERT INTO recap_overrides VALUES(42,'start',50),(42,'plus',90),(43,'start',75)");
        worker(0).sendNext();
        int offered = new RecapSubscriptions(db).plan(42L, "start").offeredQuota();
        assertThat(offered).isEqualTo(50);
        verify(messenger).trySendWithKeyboardOutcome(eq(42L),
                eq(i18n.msg(language, "bot.ai.sub_invoice", "start", offered)), any());
    }

    @ParameterizedTest
    @EnumSource(BotLanguage.class)
    void privateLocalizedReminderOnceAtOneDayEvenWithNoQuota(BotLanguage language) {
        order(42, 86_400);
        when(users.resolveLanguage(42)).thenReturn(language);
        worker(-1).sendNext();
        verifyNoInteractions(messenger);
        worker(0).sendNext();
        worker(3600).sendNext();
        String expected = i18n.msg(language, "bot.ai.pass_reminder", "2026-04-01 23:59:17");
        assertThat(expected).contains("2026-04-01 23:59:17 UTC");
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), eq(expected), argThat(keyboard -> {
            var rows = keyboard.getKeyboard();
            return rows.size() == 1 && rows.getFirst().size() == 1
                    && "ai:pass".equals(rows.getFirst().getFirst().getCallbackData())
                    && i18n.msg(language, "bot.ai.pass_title").equals(rows.getFirst().getFirst().getText());
        }));
        verifyNoMoreInteractions(messenger);
        assertThat(marker(42)).isOne();
    }

    @Test
    void onlyOneDuePaidPrivateOrderPerTickAndNeverAfterRefund() {
        order(-100, 1);
        order(0, 1);
        order(1, 0);
        order(2, 1);
        order(3, 1);
        order(4, 600);
        order(5, 400);
        order(6, 86_401);
        db.update("UPDATE recap_orders SET charge=NULL WHERE owner=2");
        db.update("UPDATE recap_orders SET refunded=1 WHERE owner=3");
        when(passes.enabled()).thenReturn(false);
        worker(0).sendNext();
        verifyNoInteractions(messenger);
        when(passes.enabled()).thenReturn(true);
        worker(0).sendNext();
        assertThat(marker(5)).isOne();
        assertThat(marker(4)).isZero();
        worker(0).sendNext();
        worker(0).sendNext();
        verify(messenger).trySendWithKeyboardOutcome(eq(4L), anyString(), any());
        verify(messenger).trySendWithKeyboardOutcome(eq(5L), anyString(), any());
        verifyNoMoreInteractions(messenger);
    }

    @Test
    void aRefundDuringLanguageLookupCancelsThePendingNotice() {
        order(42, 60);
        when(users.resolveLanguage(42)).thenAnswer(call -> {
            db.update("UPDATE recap_orders SET refunded=1 WHERE owner=42");
            return BotLanguage.EN;
        });
        worker(0).sendNext();
        verifyNoInteractions(messenger);
    }

    @ParameterizedTest
    @EnumSource(BotMessenger.SendOutcome.class)
    void onlyTransientFailuresRetryAfterBackoffAcrossRestart(BotMessenger.SendOutcome first) {
        order(42, 3600);
        when(messenger.trySendWithKeyboardOutcome(anyLong(), anyString(), any()))
                .thenReturn(first, BotMessenger.SendOutcome.DELIVERED);
        worker(0).sendNext();
        worker(1).sendNext();
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), anyString(), any());
        worker(1800).sendNext();
        verify(messenger, times(first == BotMessenger.SendOutcome.RETRYABLE_FAILURE ? 2 : 1))
                .trySendWithKeyboardOutcome(eq(42L), anyString(), any());
        assertThat(marker(42)).isOne();
    }

    @Test
    void exceptionLeavesRecoverableClaimAndDoesNotStarveOtherOwners() {
        order(42, 3600);
        order(43, 7200);
        when(messenger.trySendWithKeyboardOutcome(eq(42L), anyString(), any()))
                .thenThrow(new IllegalStateException("network")).thenReturn(BotMessenger.SendOutcome.DELIVERED);
        worker(0).sendNext();
        long retryAt = marker(42);
        assertThat(retryAt).isBetween(NOW.getEpochSecond() + 60, NOW.getEpochSecond() + 1800);
        worker(1).sendNext();
        assertThat(marker(43)).isOne();
        worker(retryAt - NOW.getEpochSecond()).sendNext();
        assertThat(marker(42)).isOne();
    }

    @Test
    void scheduledTicksDoNotQueueMoreSendsWhileTelegramIsSlow() throws Exception {
        order(42, 600);
        order(43, 1200);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var task = worker(0);
        when(messenger.trySendWithKeyboardOutcome(eq(42L), anyString(), any())).thenAnswer(call -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return BotMessenger.SendOutcome.DELIVERED;
        });
        try {
            when(passes.enabled()).thenReturn(false);
            task.tick();
            when(passes.enabled()).thenReturn(true);
            task.tick();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            task.tick();
            task.tick();
            release.countDown();
            verify(messenger, timeout(5000)).trySendWithKeyboardOutcome(eq(42L), anyString(), any());
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> marker(42) == 1);
            assertThat(marker(43)).isZero();
        } finally {
            release.countDown();
            task.stop();
        }
    }

    @Test
    void staleReaderCannotClaimTheSameOrderTwice() throws Exception {
        order(42, 3600);
        var bothRead = new CountDownLatch(2);
        when(users.resolveLanguage(42)).thenAnswer(call -> {
            bothRead.countDown();
            assertThat(bothRead.await(5, TimeUnit.SECONDS)).isTrue();
            return BotLanguage.EN;
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(worker(0)::sendNext);
            var two = pool.submit(worker(0)::sendNext);
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
        }
        verify(messenger).trySendWithKeyboardOutcome(eq(42L), anyString(), any(InlineKeyboardMarkup.class));
        assertThat(marker(42)).isOne();
    }
}
