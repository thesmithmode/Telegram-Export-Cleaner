package com.tcleaner.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.ai.AiProviders;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RecapOverlappingPaymentsTest {
    private static final long TERM = 30 * 86400L;
    private final AiProviders providers = mock(AiProviders.class);
    private final AiProviders.Adapter adapter = mock(AiProviders.Adapter.class);
    private JdbcTemplate db;
    private RecapPasses passes;

    @BeforeEach
    void init(@TempDir Path folder) {
        db = RecapPassesTest.database(folder);
        when(providers.get("openai")).thenReturn(adapter);
        when(adapter.id()).thenReturn("openai");
        when(adapter.models()).thenReturn(List.of());
        passes = restarted();
    }

    private RecapPasses restarted() {
        return new RecapPasses(db, RecapPassesTest.vault(db), providers, new ObjectMapper(), RecapPassesTest.CONFIG, "", "fixture terms", 999L);
    }

    private String approve() {
        db.update("UPDATE recap_orders SET reserved_until=0 WHERE owner=42 AND checkout IS NOT NULL");
        var id = passes.order(42);
        assertThat(passes.approve(42, id, "checkout-" + id, "XTR", passes.price)).isTrue();
        return id;
    }

    private boolean receipt(String id, boolean refund) {
        return passes.record(42, id, "XTR", passes.price, "charge-" + id, refund);
    }

    private long expiry(String id) {
        return db.queryForObject("SELECT expires FROM recap_orders WHERE id=?", Long.class, id);
    }

    @Test
    void lateReceiptSurvivesPauseAndRestartWithoutTakingOverAnExhaustedPeriod() {
        var late = approve();
        var current = approve();
        db.update("UPDATE recap_sales SET paused=1");
        assertThat(receipt(current, false)).isTrue();
        db.update("UPDATE recap_orders SET expires=expires-600,remaining=0 WHERE id=?", current);
        long end = expiry(current);
        assertThat(receipt(late, false)).isTrue();
        passes = restarted();
        assertThat(receipt(late, false)).isFalse();
        assertThat(expiry(late)).isEqualTo(end + TERM);
        var active = passes.access(42).orElseThrow();
        assertThat(active.id()).isEqualTo(current);
        assertThat(active.remaining()).isZero();
        assertThatThrownBy(() -> passes.generate(42, late, "Q", "T", () -> {}))
                .isInstanceOf(RecapPasses.Exhausted.class);
        verify(adapter, never()).generateRecap(any(), any(), anyString(), anyString());
        db.update("UPDATE recap_orders SET expires=expires-? WHERE owner=42", TERM);
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo(late);
        when(adapter.generateRecap(any(), any(), anyString(), anyString())).thenReturn("Answer");
        assertThat(passes.generate(42, late, "Q", "T", () -> {})).isEqualTo("Answer");
    }

    @Test
    void refundsRemoveOnlyTheirOwnUnusedTimeAndNeverResurrectAnOrder() {
        var first = approve();
        var middle = approve();
        var last = approve();
        var reversed = approve();
        assertThat(receipt(first, false)).isTrue();
        db.update("UPDATE recap_orders SET expires=unixepoch()+600 WHERE id=?", first);
        long end = expiry(first);
        assertThat(receipt(middle, false)).isTrue();
        assertThat(receipt(last, false)).isTrue();
        assertThat(receipt(reversed, true)).isTrue();
        assertThat(receipt(reversed, false)).isFalse();
        assertThat(expiry(last)).isEqualTo(end + 2 * TERM);
        assertThat(receipt(middle, true)).isTrue();
        passes = restarted();
        assertThat(receipt(middle, true)).isFalse();
        assertThat(expiry(first)).isEqualTo(end);
        assertThat(expiry(last)).isEqualTo(end + TERM);
        long before = Instant.now().getEpochSecond();
        assertThat(receipt(first, true)).isTrue();
        assertThat(receipt(first, true)).isFalse();
        assertThat(expiry(last)).isBetween(before + TERM, Instant.now().getEpochSecond() + TERM);
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo(last);
    }

    @Test
    void parallelReceiptsReserveTwoFullPeriods() throws Exception {
        var a = approve();
        var b = approve();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return receipt(a, false); });
            var right = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return receipt(b, false); });
            assertThat(left.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(right.get(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(Math.abs(expiry(a) - expiry(b))).isEqualTo(TERM);
        assertThat(passes.active(42).orElseThrow().expires()).isEqualTo(Math.min(expiry(a), expiry(b)));
    }

    @Test
    void renewalReminderIsDueOnlyAtTheFinalExpiryIncludingAfterRefund() {
        var first = approve();
        var next = approve();
        assertThat(receipt(first, false)).isTrue();
        db.update("UPDATE recap_orders SET expires=unixepoch()+600 WHERE id=?", first);
        assertThat(receipt(next, false)).isTrue();
        var messenger = mock(BotMessenger.class);
        var users = mock(BotUserUpserter.class);
        when(users.resolveLanguage(42)).thenReturn(BotLanguage.RU);
        when(messenger.trySendWithKeyboardOutcome(anyLong(), anyString(), any()))
                .thenReturn(BotMessenger.SendOutcome.DELIVERED);
        var reminders = new RecapReminders(db, passes, users, messenger,
                new BotI18n(new BotI18nConfig().botMessageSource()), Clock.systemUTC());
        try {
            reminders.sendNext();
            verifyNoInteractions(messenger);
            assertThat(receipt(next, true)).isTrue();
            reminders.sendNext();
            reminders.sendNext();
            verify(messenger).trySendWithKeyboardOutcome(eq(42L), anyString(), any());
        } finally {
            reminders.stop();
        }
    }

    @Test
    void failedQueueShiftRollsBackRefundAndCanRetryWithoutChangingAnotherOwner() {
        var current = approve();
        var next = approve();
        assertThat(receipt(current, false)).isTrue();
        db.update("UPDATE recap_orders SET expires=unixepoch()+600 WHERE id=?", current);
        assertThat(receipt(next, false)).isTrue();
        long nextEnd = expiry(next);
        var other = passes.order(43);
        assertThat(passes.approve(43, other, "other", "XTR", passes.price)).isTrue();
        assertThat(passes.record(43, other, "XTR", passes.price, "other", false)).isTrue();
        long otherEnd = expiry(other);
        db.execute("""
                CREATE TRIGGER reject_shift BEFORE UPDATE OF expires ON recap_orders
                WHEN NEW.expires<OLD.expires BEGIN SELECT RAISE(ABORT,'simulated write failure'); END
                """);
        assertThatThrownBy(() -> receipt(current, true)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(restarted().active(42).orElseThrow().id()).isEqualTo(current);
        assertThat(expiry(next)).isEqualTo(nextEnd);
        db.execute("DROP TRIGGER reject_shift");
        assertThat(receipt(current, true)).isTrue();
        assertThat(expiry(next)).isLessThan(nextEnd);
        assertThat(expiry(other)).isEqualTo(otherEnd);
    }

    @Test
    void expiredOrderRefundDoesNotShortenItsSuccessor() {
        var old = approve();
        assertThat(receipt(old, false)).isTrue();
        db.update("UPDATE recap_orders SET expires=unixepoch()-1 WHERE id=?", old);
        var renewal = approve();
        assertThat(receipt(renewal, false)).isTrue();
        long end = expiry(renewal);
        assertThat(receipt(old, true)).isTrue();
        assertThat(expiry(renewal)).isEqualTo(end);
        assertThat(passes.active(42).orElseThrow().id()).isEqualTo(renewal);
    }
}
