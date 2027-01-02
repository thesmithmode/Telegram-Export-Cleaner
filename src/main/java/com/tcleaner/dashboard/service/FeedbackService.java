package com.tcleaner.dashboard.service;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.util.Objects;

import static com.tcleaner.dashboard.config.CacheConfig.FEEDBACK_RATE_LIMIT;

/**
 * Доставка feedback админу через бот. Rate-limit 1/5min per botUserId:
 * дешевле полноценной антиспам-системы и достаточно при низкой частоте жалоб.
 * ADMIN → {@link Result#FORBIDDEN} чтобы не было петли self-feedback.
 * TG API down → {@link Result#SEND_FAILED} + eviction слота: юзер retry без штрафа.
 */
@Service
public class FeedbackService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

    public enum Result { SENT, RATE_LIMITED, SEND_FAILED, FORBIDDEN, BLOCKED }

    public static final String BLOCK_PREFIX = "feedback:block:";
    public static final String UNBLOCK_PREFIX = "feedback:unblock:";

    @Nullable
    private final BotMessenger messenger;
    private final BotUserRepository botUsers;
    private final Cache rateLimit;
    private final long adminTelegramId;
    private final BotI18n i18n;
    @Autowired private com.tcleaner.bot.SupportMessages history;

    // Optional BotMessenger: без токена бота сервис живёт и отдаёт 503,
    // вместо отказа всего application context.
    public FeedbackService(@Autowired(required = false) @Nullable BotMessenger messenger,
                           BotUserRepository botUsers,
                           CacheManager cacheManager,
                           BotI18n i18n,
                           @Value("${dashboard.auth.admin.telegram-id}") long adminTelegramId) {
        this.messenger = messenger;
        this.botUsers = botUsers;
        this.i18n = i18n;
        this.rateLimit = Objects.requireNonNull(
                cacheManager.getCache(FEEDBACK_RATE_LIMIT),
                "cache " + FEEDBACK_RATE_LIMIT + " is not configured (see CacheConfig)");
        this.adminTelegramId = adminTelegramId;
    }

    private static final String REPLY = "billing:reply:";

    public String billingTopic(long owner, String action) {
        if ("billing:support".equals(action)) return "support_button";
        if ("billing:refund".equals(action)) return "refund_button";
        if ("billing:help".equals(action)) return "payment_help";
        if (owner != adminTelegramId || owner <= 0 || !action.startsWith(REPLY)) return null;
        try {
            long target = Long.parseLong(action.substring(REPLY.length()));
            return target > 0 && target != owner ? "reply_button" : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    public Result submitBilling(long owner, String action, String message) {
        String topic = billingTopic(owner, action);
        if (topic == null) return Result.FORBIDDEN;
        if ("reply_button".equals(topic)) {
            long target = Long.parseLong(action.substring(REPLY.length()));
            return deliveryResult(messenger != null && messenger.sendSensitive(target, message, null));
        }
        return submit(owner, message, topic);
    }

    public Result submit(long botUserId, String rawMessage) {
        return submit(botUserId, rawMessage, null);
    }

    sealed interface Preparation permits Notification, Rejected {}
    record Notification(long sender, long recipient, String text, InlineKeyboardMarkup keyboard)
            implements Preparation {}
    record Rejected(Result reason) implements Preparation {}

    private Result submit(long botUserId, String rawMessage, String topic) {
        return switch (prepare(botUserId, rawMessage, topic)) {
            case Rejected rejected -> rejected.reason();
            case Notification pending -> complete(pending, messenger.trySendWithKeyboard(
                    pending.recipient(), pending.text(), pending.keyboard()));
        };
    }

    Preparation prepare(long botUserId, String rawMessage, String topic) {
        Objects.requireNonNull(rawMessage, "rawMessage");
        if (messenger == null) {
            log.warn("Feedback rejected (messenger unavailable, bot token missing) botUserId={}", botUserId);
            return new Rejected(Result.SEND_FAILED);
        }
        if (botUserId == adminTelegramId) {
            log.info("Feedback FORBIDDEN: admin self-feedback blocked botUserId={}", botUserId);
            return new Rejected(Result.FORBIDDEN);
        }

        BotUser user = botUsers.findById(botUserId).orElse(null);
        if (topic == null && user != null && user.isFeedbackBlocked()) {
            return new Rejected(Result.BLOCKED);
        }

        return reserve(botUserId, user, rawMessage, topic);
    }

    Preparation reserve(long botUserId, BotUser user, String rawMessage, String topic) {
        // putIfAbsent — атомарный CAS claim слота, без гонки check-then-act.
        if (rateLimit.putIfAbsent(botUserId, Boolean.TRUE) != null) {
            log.info("Feedback RATE_LIMITED botUserId={}", botUserId);
            return new Rejected(Result.RATE_LIMITED);
        }

        String username = user != null ? user.getUsername() : null;
        String displayName = user != null ? user.getDisplayName() : null;

        BotLanguage adminLanguage;
        try {
            adminLanguage = botUsers.findById(adminTelegramId).map(BotUser::getLanguage)
                    .flatMap(BotLanguage::fromCode).orElse(BotLanguage.EN);
        } catch (RuntimeException ex) {
            // Telegram was not called. This lookup must not consume the sender's reserved slot.
            rateLimit.evict(botUserId);
            throw ex;
        }
        String text = format(adminLanguage, botUserId, username, displayName, rawMessage.trim());
        InlineKeyboardMarkup keyboard;
        if (topic == null) {
            keyboard = moderationKeyboard(adminLanguage, botUserId);
        } else {
            text = "/paysupport · " + i18n.msg(adminLanguage, "bot.ai." + topic) + "\n" + text;
            keyboard = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(
                    InlineKeyboardButton.builder().text(i18n.msg(adminLanguage, "bot.ai.reply_button"))
                            .callbackData(REPLY + botUserId).build())).build();
        }
        if (history != null) {
            try {
                history.incoming(botUserId, rawMessage.trim());
            } catch (RuntimeException unavailable) {
                rateLimit.evict(botUserId);
                log.warn("Feedback archive unavailable, notification withheld");
                return new Rejected(Result.SEND_FAILED);
            }
        }
        return new Notification(botUserId, adminTelegramId, text, keyboard);
    }

    Result complete(Notification pending, boolean delivered) {
        if (!delivered) {
            rateLimit.evict(pending.sender());
            log.warn("Feedback SEND_FAILED: TG API failure для botUserId={}", pending.sender());
        } else {
            log.info("Feedback SENT админу: botUserId={} chars={}", pending.sender(), pending.text().length());
        }
        return deliveryResult(delivered);
    }

    static Result deliveryResult(boolean delivered) {
        return delivered ? Result.SENT : Result.SEND_FAILED;
    }

    /** Both actor and destination must be the configured admin's private chat. */
    public boolean moderate(long actorId, long chatId, long targetId, boolean blocked) {
        if (adminTelegramId <= 0 || actorId != adminTelegramId || chatId != adminTelegramId
                || targetId <= 0 || targetId == adminTelegramId) {
            return false;
        }
        return botUsers.setFeedbackBlocked(targetId, blocked) == 1;
    }

    InlineKeyboardMarkup moderationKeyboard(BotLanguage language, long userId) {
        return InlineKeyboardMarkup.builder()
                .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text(i18n.msg(language, "bot.ai.reply_button"))
                        .callbackData(REPLY + userId).build()))
                .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text(i18n.msg(language, "bot.feedback.admin.block_button"))
                        .callbackData(BLOCK_PREFIX + userId).build()))
                .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                        .text(i18n.msg(language, "bot.feedback.admin.unblock_button"))
                        .callbackData(UNBLOCK_PREFIX + userId).build()))
                .build();
    }

    // Plain-text: отправка идёт без parse_mode, поэтому Markdown/HTML спецсимволы
    // в message не интерпретируются — injection в TG невозможен.
    private String format(BotLanguage language, long botUserId, String username, String displayName,
                          String message) {
        String handle = (username == null || username.isBlank())
                ? i18n.msg(language, "bot.feedback.admin.unnamed") : "@" + username;
        String name = (displayName == null || displayName.isBlank()) ? "—" : displayName;
        return i18n.msg(language, "bot.feedback.admin.notification", handle, Long.toString(botUserId), name, message);
    }
}
