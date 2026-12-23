package com.tcleaner.bot;

import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Remind the paying Telegram user privately before the end of the paid period. */
@Component
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class RecapReminders {
    private static final Logger log = LoggerFactory.getLogger(RecapReminders.class);
    private static final DateTimeFormatter UTC = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final long DAY = 86_400;
    private static final long RETRY_DELAY = 900;

    // 0 = pending, 1 = terminal, otherwise the earliest UTC epoch second at
    // which another worker can retry after a transient error or a restart.
    private static final String DUE = """
            owner>0 AND charge IS NOT NULL AND refunded=0 AND reminder<>1
            AND expires>? AND expires<=? AND reminder<=?
            AND ((plan_id IS NOT NULL AND remaining>0) OR NOT EXISTS (
                SELECT 1 FROM recap_orders other
                WHERE other.owner=recap_orders.owner AND other.refunded=0 AND other.charge IS NOT NULL
                  AND (other.expires>recap_orders.expires
                       OR (other.expires=recap_orders.expires AND other.id>recap_orders.id))
            ))
            """;
    private record Order(String id, long owner, long expires) {}

    private final JdbcTemplate db;
    private final RecapPasses passes;
    private final BotUserUpserter users;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final Clock clock;
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(
            0, 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Thread.ofVirtual().name("recap-reminder-", 0).factory(), new ThreadPoolExecutor.DiscardPolicy());

    @Autowired
    RecapReminders(JdbcTemplate db, RecapPasses passes, BotUserUpserter users, BotMessenger messenger, BotI18n i18n) {
        this(db, passes, users, messenger, i18n, Clock.systemUTC());
    }

    RecapReminders(JdbcTemplate db, RecapPasses passes, BotUserUpserter users, BotMessenger messenger,
                   BotI18n i18n, Clock clock) {
        this.db = db;
        this.passes = passes;
        this.users = users;
        this.messenger = messenger;
        this.i18n = i18n;
        this.clock = clock;
    }

    // One order per tick. A slow Telegram request skips ticks instead of
    // blocking other scheduled jobs or building up a notification backlog.
    @Scheduled(fixedDelay = 2_000)
    void tick() {
        if (passes.enabled()) {
            sender.execute(this::sendNext);
        }
    }

    @PreDestroy
    void stop() {
        sender.shutdownNow();
    }

    void sendNext() {
        if (!passes.enabled()) return;
        try {
            long now = clock.instant().getEpochSecond();
            long window = passes.recurringEnabled() ? 3 * DAY : DAY;
            var due = db.query("SELECT id,owner,expires FROM recap_orders WHERE " + DUE
                            + " ORDER BY expires,id LIMIT 1",
                    (rs, row) -> new Order(rs.getString(1), rs.getLong(2), rs.getLong(3)),
                    now, now + window, now);
            if (due.isEmpty()) {
                if (passes.recurringEnabled()) inviteToNextPlan(now);
                return;
            }
            Order order = due.getFirst();
            var language = users.resolveLanguage(order.owner());
            String end = UTC.format(Instant.ofEpochSecond(order.expires()));
            String text = passes.recurringEnabled()
                    ? db.query("""
                        SELECT plan_id,remaining,EXISTS(SELECT 1 FROM recap_checkouts c
                            WHERE c.first_charge=recap_orders.contract_charge AND c.stop_after IS NOT NULL)
                        FROM recap_orders WHERE id=? AND plan_id IS NOT NULL
                        """, (rs, row) -> rs.getBoolean(3)
                            ? i18n.msg(language, "bot.ai.paid_bucket", rs.getInt(2), end + " UTC")
                            : i18n.msg(language, "bot.ai.sub_status", rs.getString(1), end), order.id())
                        .stream().findFirst().orElseGet(() -> i18n.msg(language, "bot.ai.pass_reminder", end))
                    : i18n.msg(language, "bot.ai.pass_reminder", end);
            var button = InlineKeyboardButton.builder().text(i18n.msg(language, "bot.ai.pass_title"))
                    .callbackData("ai:pass").build();
            var keyboard = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(button)).build();

            // Recheck the expiry and refund state when acquiring the lease.
            // No SQLite lock is held during the rate-limited Telegram call.
            now = clock.instant().getEpochSecond();
            long lease = now + RETRY_DELAY;
            if (db.update("UPDATE recap_orders SET reminder=? WHERE id=? AND owner=? AND expires=? AND " + DUE,
                    lease, order.id(), order.owner(), order.expires(), now, now + window, now) != 1) return;
            var outcome = messenger.trySendWithKeyboardOutcome(order.owner(), text, keyboard);
            if (outcome != BotMessenger.SendOutcome.RETRYABLE_FAILURE) {
                db.update("UPDATE recap_orders SET reminder=1 WHERE id=? AND reminder=?", order.id(), lease);
            }
        } catch (RuntimeException unavailable) {
            log.warn("Unable to deliver recap reminder. Pending reminders will be reconsidered.");
        }
    }

    private record Invitation(long owner, String plan, long expires, int price, int quota) { }

    private static final String ELIGIBLE_INVITATIONS = """
                SELECT r.owner,r.pending_plan,r.expires,p.price AS price,COALESCE(personal.quota,p.quota) AS quota
                FROM recap_recurring r JOIN recap_plans p ON p.id=r.pending_plan
                LEFT JOIN recap_overrides personal ON personal.owner=r.owner AND personal.plan_id=p.id
                WHERE r.cancelled=1 AND r.pending_plan IS NOT NULL
                  AND r.expires<=? AND r.expires>? AND r.notice_after<=?
                  AND (p.enabled=1 OR (p.id='pro' AND EXISTS (
                      SELECT 1 FROM recap_plans WHERE enabled=1 AND price>0)))
                  AND p.price>0 AND (SELECT paused FROM recap_sales WHERE id=1)=0
                  AND NOT EXISTS(SELECT 1 FROM recap_orders o WHERE o.owner=r.owner AND o.refunded=0
                      AND o.charge IS NOT NULL AND o.expires>?)
                """;

    // Only the subscriber can authorize the next recurring invoice at a different price.
    private void inviteToNextPlan(long now) {
        var due = db.query(ELIGIBLE_INVITATIONS + " ORDER BY r.expires,r.owner LIMIT 1",
                (rs, i) -> new Invitation(rs.getLong(1), rs.getString(2), rs.getLong(3),
                rs.getInt(4), rs.getInt(5)), now, now - 7 * DAY, now, now);
        if (due.isEmpty()) return;
        var invite = due.getFirst();
        var language = users.resolveLanguage(invite.owner());
        boolean retired = "pro".equals(invite.plan());
        var button = InlineKeyboardButton.builder()
                .text(retired ? i18n.msg(language, "bot.subui.plans")
                        : i18n.msg(language, "bot.ai.sub_pay", invite.price()))
                .callbackData(retired ? "ai:plans" : "ai:plan:" + invite.plan()).build();
        var menu = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(button)).build();
        // Settings, price, allowance or a new payment may change while preparing
        // the message. A stale offer must not consume the week-long notice slot.
        now = clock.instant().getEpochSecond();
        if (db.update("""
                UPDATE recap_recurring SET notice_after=? WHERE owner=? AND expires=? AND pending_plan=?
                AND EXISTS (SELECT 1 FROM (
                """ + ELIGIBLE_INVITATIONS + """
                ) current_offer WHERE current_offer.owner=recap_recurring.owner AND price=? AND quota=?)
                """, now + RETRY_DELAY, invite.owner(), invite.expires(), invite.plan(),
                now, now - 7 * DAY, now, now, invite.price(), invite.quota()) != 1) return;
        var outcome = messenger.trySendWithKeyboardOutcome(invite.owner(),
                retired ? i18n.msg(language, "bot.ai.sub_retired")
                        : i18n.msg(language, "bot.ai.sub_invoice", invite.plan(), invite.quota()), menu);
        if (outcome != BotMessenger.SendOutcome.RETRYABLE_FAILURE) {
            db.update("""
                    UPDATE recap_recurring SET notice_after=? WHERE owner=? AND expires=?
                    AND pending_plan=? AND notice_after=?
                    """, now + 8 * DAY, invite.owner(), invite.expires(), invite.plan(), now + RETRY_DELAY);
        }
    }
}
