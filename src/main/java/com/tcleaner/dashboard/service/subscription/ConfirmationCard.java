package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Builds the text, buttons and tokens for one owner's confirmation card. */
final class ConfirmationCard {
    private static final DateTimeFormatter DEADLINE = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final BotI18n i18n;
    private final BotKeyboards keyboards;

    ConfirmationCard(BotI18n i18n, BotKeyboards keyboards) {
        this.i18n = i18n;
        this.keyboards = keyboards;
    }

    static Map<Long, List<ChatSubscription>> groups(List<ChatSubscription> due) {
        var groups = due.stream().collect(Collectors.groupingBy(ChatSubscription::getBotUserId,
                LinkedHashMap::new, Collectors.toList()));
        groups.replaceAll((owner, rows) -> rows.stream().limit(BotKeyboards.CONFIRMATION_CARD_SIZE).toList());
        return groups;
    }

    record Prepared(String text, InlineKeyboardMarkup keyboard, Map<Long, String> tokens) { }

    Prepared prepare(List<ChatSubscription> rows, Map<Long, Chat> chats, BotLanguage lang, boolean reminder) {
        boolean group = rows.size() > 1;
        var tokens = new LinkedHashMap<Long, String>();
        String key = reminder ? "bot.sub.confirm.reminder"
                : group ? "bot.sub.confirm.batch" : "bot.sub.confirm.request";
        StringBuilder text = new StringBuilder(i18n.msg(lang, key));
        for (var row : rows) {
            String token = reminder ? row.getConfirmToken()
                    : (group ? "g" : "") + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            tokens.put(row.getId(), token);
            if (row.getChatRefId() == null && !reminder) continue;
            text.append(group ? "\n" + tokens.size() + ". " : "\n\n");
            text.append(scheduleLabel(row, chats.get(row.getChatRefId()), lang));
            if (reminder) text.append(" · ").append(DEADLINE.format(
                    row.getConfirmSentAt().plus(SubscriptionService.CONFIRMATION_WINDOW)));
        }
        long first = rows.getFirst().getId();
        var keyboard = group ? keyboards.confirmationChoices(lang, tokens)
                : keyboards.subConfirmKeyboard(lang, first, tokens.get(first));
        return new Prepared(text.toString(), keyboard, tokens);
    }

    private String scheduleLabel(ChatSubscription row, Chat chat, BotLanguage lang) {
        String name = chat == null ? "#" + row.getChatRefId() : chat.getChatIdRaw();
        if (name.length() > 96) name = name.substring(0, 95) + "…";
        if (chat != null && chat.getTopicId() != null) name += " / " + chat.getTopicId();
        int period = List.of(24, 48, 72, 168).indexOf(row.getPeriodHours());
        return name + " · " + i18n.msg(lang, "bot.subui.period." + period) + " · "
                + row.getDesiredTimeMsk() + (lang == BotLanguage.RU ? " МСК" : " MSK");
    }
}
