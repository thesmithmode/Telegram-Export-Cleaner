package com.tcleaner.bot;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

/** Best effort. Only committed payments enter this queue. Never send raw diagnostics to Telegram. */
@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
class OwnerAlerts {
    enum Fault {
        TIMEOUT("Создание пересказа", "Сервис ИИ не ответил вовремя", true),
        OVERLOAD("Создание пересказа", "Сервис ИИ временно перегружен", true),
        NETWORK("Создание пересказа", "Ошибка связи с сервисом ИИ", true),
        GENERATION("Создание пересказа", "Техническая ошибка", true),
        DELIVERY("Доставка пересказа", "Нет подтверждения доставки", false),
        DELIVERY_ACK("Подтверждение доставки пересказа", "Файлы отправлены. Трижды не удалось подтвердить доставку. Повтор через час", false),
        RESERVE("Обработка пересказа", "Не удалось подтвердить возврат резерва", false),
        EXPORT("Экспорт", "Техническая ошибка", false),
        EXPORT_TIMEOUT("Экспорт", "Истекло время ожидания", false),
        FILE("Доставка экспорта", "Нет подтверждения доставки", false),
        PAYMENT("Оплата подписки", "Не удалось обработать платёж", false);

        final String operation;
        final String reason;
        final boolean released;

        Fault(String operation, String reason, boolean released) {
            this.operation = operation;
            this.reason = reason;
            this.released = released;
        }
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy")
            .withZone(ZoneId.of("Europe/Moscow"));
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm")
            .withZone(ZoneId.of("Europe/Moscow"));
    private record Incident(Instant first, Set<Long> users) {}
    private record Payment(long user, String charge) {}
    private record Retry(SendMessage message, Instant due, int attempts) {}
    private final Map<Fault, Incident> incidents = new EnumMap<>(Fault.class);
    private final Map<Payment, Boolean> receipts = new LinkedHashMap<>();
    private final ArrayList<Retry> retries = new ArrayList<>();
    private final BotMessenger messenger;
    private final JdbcTemplate db;
    private final long admin;
    private final String url;

    OwnerAlerts(BotMessenger messenger, JdbcTemplate db,
                @Value("${dashboard.auth.admin.telegram-id:0}") long admin,
                @Value("${dashboard.mini-app.url:}") String url) {
        this.messenger = messenger;
        this.db = db;
        this.admin = admin;
        this.url = url;
    }

    synchronized void paid(long owner, String charge) {
        if (admin > 0 && charge != null) receipts.put(new Payment(owner, charge), true);
    }

    synchronized void failed(long owner, Fault fault) {
        if (admin > 0 && owner > 0) {
            incidents.computeIfAbsent(fault, ignored -> new Incident(Instant.now(), new HashSet<>())).users.add(owner);
        }
    }

    void exportFailed(Long owner, String reason) {
        if (owner == null || reason == null) return;
        // Worker emits access failures as localized descriptions. Only known technical outcomes qualify.
        switch (reason) {
            case "Export timed out" -> failed(owner, Fault.EXPORT_TIMEOUT);
            case "Export failed", "SESSION_INVALID" -> failed(owner, Fault.EXPORT);
            case "Failed to deliver export", "Telegram did not confirm the empty subscription notification" ->
                    failed(owner, Fault.FILE);
            default -> { /* private chats, user input, unsupported targets */ }
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean sending = new java.util.concurrent.atomic.AtomicBoolean();

    @Scheduled(fixedDelay = 15000)
    void dispatch() {
        synchronized (this) {
            if (receipts.isEmpty() && incidents.isEmpty() && retries.isEmpty()) return;
        }
        if (sending.compareAndSet(false, true)) {
            Thread.startVirtualThread(() -> {
                try {
                    flush();
                } finally {
                    sending.set(false);
                }
            });
        }
    }

    void flush() {
        flush(Instant.now());
    }

    void flush(Instant now) {
        var payments = new ArrayList<Payment>();
        var due = new ArrayList<Retry>();
        var errors = new EnumMap<Fault, Incident>(Fault.class);
        synchronized (this) {
            payments.addAll(receipts.keySet());
            receipts.clear();
            errors.putAll(incidents);
            incidents.clear();
            retries.removeIf(retry -> {
                if (retry.due.isAfter(now)) return false;
                due.add(retry);
                return true;
            });
        }
        due.forEach(retry -> deliver(retry.message, retry.attempts < 1, retry.attempts));
        payments.forEach(p -> send(p.user, false, () -> payment(p)));
        errors.forEach((fault, incident) -> {
            Long user = incident.users.size() == 1 ? incident.users.iterator().next() : null;
            send(user, true, () -> failure(user, fault, incident));
        });
    }

    private String identity(long user) {
        String username = db.query("SELECT username FROM bot_users WHERE bot_user_id=?",
                rs -> rs.next() ? rs.getString(1) : null, user);
        return (username == null || username.isBlank() ? "" : "👤 @" + HtmlUtils.htmlEscape(username) + "\n")
                + "🆔 " + user;
    }

    private String payment(Payment payment) {
        return db.query("""
                SELECT COALESCE(plan_id,'legacy'),price,quota,expires,
                  CASE WHEN contract_charge<>charge THEN 'Автопродление'
                    WHEN EXISTS(SELECT 1 FROM recap_orders prev WHERE prev.owner=o.owner
                        AND prev.charge IS NOT NULL AND (prev.created,prev.rowid)<(o.created,o.rowid))
                    THEN 'Повторная покупка' ELSE 'Первая покупка' END
                FROM recap_orders o WHERE owner=? AND charge=? AND refunded=0
                UNION ALL
                SELECT plan_id,price,quota_delta,expires,'Повторная покупка'
                FROM recap_adjustments WHERE owner=? AND charge=? AND refunded=0
                """, (rs, i) -> "<b>💰 Оплата подписки</b>\n\n" + identity(payment.user)
                + "\n💎 Тариф — " + HtmlUtils.htmlEscape(rs.getString(1))
                + "\n⭐ Оплачено — " + rs.getInt(2) + " Stars\n🔹 Начислено — " + rs.getInt(3)
                + " токенов\n📅 Действует до " + DATE.format(Instant.ofEpochSecond(rs.getLong(4)))
                + "\n\n🔄 " + rs.getString(5), payment.user, payment.charge, payment.user, payment.charge)
                .stream().findFirst().orElse(null);
    }

    private String failure(Long user, Fault fault, Incident incident) {
        String title = fault.released ? "Сбой при создании пересказа" : "Сбой";
        String who = "Затронуто пользователей — " + incident.users.size();
        if (user != null) {
            String plan = db.query("""
                    SELECT COALESCE(plan_id,'legacy') FROM recap_orders WHERE owner=? AND charge IS NOT NULL
                      AND refunded=0 AND expires>unixepoch() AND created<=unixepoch()
                    ORDER BY created DESC,rowid DESC LIMIT 1
                    """, rs -> rs.next() ? rs.getString(1) : "—", user);
            who = identity(user) + "\n💎 Тариф — " + ("—".equals(plan) ? plan : HtmlUtils.htmlEscape(plan));
        }
        return "<b>⚠️ " + title + "</b>\n\n" + who + "\n\n📋 Операция — " + fault.operation
                + "\n❌ Причина — " + fault.reason + (fault.released ? "\n🔹 Токены не списаны" : "")
                + "\n📅 " + TIME.format(incident.first) + " МСК";
    }

    private void send(Long user, boolean incident, java.util.function.Supplier<String> body) {
        try {
            String text = body.get();
            if (text == null) return;
            var message = SendMessage.builder().chatId(Long.toString(admin)).text(text).parseMode("HTML");
            var keyboard = InlineKeyboardMarkup.builder();
            boolean hasButtons = incident && user != null;
            if (hasButtons) {
                keyboard.keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text("Написать пользователю").callbackData("contact:write:" + user).build()));
            }
            if (user != null && url != null && url.startsWith("https://")) {
                try {
                    var target = URI.create(url).resolve("/dashboard/user/" + user);
                    if (target.getHost() != null && !"localhost".equals(target.getHost())) {
                        var button = InlineKeyboardButton.builder().text("Открыть пользователя").url(target.toString()).build();
                        keyboard.keyboardRow(new InlineKeyboardRow(button));
                        hasButtons = true;
                    }
                } catch (IllegalArgumentException ignored) {
                    // A broken dashboard URL must not suppress the alert itself.
                }
            }
            if (hasButtons) message.replyMarkup(keyboard.build());
            deliver(message.build(), true, 0);
        } catch (Exception failure) {
            LoggerFactory.getLogger(OwnerAlerts.class).warn("Owner notification unavailable ({})",
                    failure.getClass().getSimpleName());
        }
    }

    private void deliver(SendMessage message, boolean allowRetry, int attempts) {
        try {
            if (messenger.sendOwnerAlert(message) == null) {
                LoggerFactory.getLogger(OwnerAlerts.class).warn("Owner notification unavailable: empty Telegram response");
            }
        } catch (TelegramApiRequestException rejected) {
            var parameters = rejected.getParameters();
            Integer delay = parameters == null ? null : parameters.getRetryAfter();
            Integer status = rejected.getErrorCode();
            if (allowRetry && Integer.valueOf(429).equals(rejected.getErrorCode())
                    && delay != null && delay >= 1 && delay <= 60) {
                synchronized (this) {
                    retries.add(new Retry(message, Instant.now().plusSeconds(delay), attempts + 1));
                }
                LoggerFactory.getLogger(OwnerAlerts.class).warn(
                        "Owner notification hit Telegram status {}; retry scheduled after {}s", status, delay);
                return;
            }
            if (allowRetry && status != null && status >= 500 && status < 600) {
                scheduleRetry(message, attempts);
                LoggerFactory.getLogger(OwnerAlerts.class).warn(
                        "Owner notification hit Telegram status {}; one bounded retry scheduled", status);
                return;
            }
            LoggerFactory.getLogger(OwnerAlerts.class).warn("Owner notification unavailable (Telegram status {})", status);
        } catch (Exception failure) {
            if (allowRetry) {
                scheduleRetry(message, attempts);
                LoggerFactory.getLogger(OwnerAlerts.class).warn("Owner notification unavailable; one bounded retry scheduled ({})",
                        failure.getClass().getSimpleName());
                return;
            }
            LoggerFactory.getLogger(OwnerAlerts.class).warn("Owner notification unavailable ({})", failure.getClass().getSimpleName());
        }
    }

    private synchronized void scheduleRetry(SendMessage message, int attempts) {
        retries.add(new Retry(message, Instant.now().plusSeconds(2), attempts + 1));
    }
}
