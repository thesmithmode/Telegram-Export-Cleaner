package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

import java.nio.charset.StandardCharsets;

record BotTerminalMessage(String text, InlineKeyboardMarkup keyboard) {
    static BotTerminalMessage render(BotI18n i18n, BotLanguage lang, StatsEventPayload payload, boolean delivered) {
        StatsEventType type = payload.getType();
        String key = switch (type) {
            case EXPORT_CANCELLED -> "bot.cancel.ok";
            case EXPORT_FAILED -> delivered ? "bot.task.status_sent" : "bot.task.failed";
            default -> "bot.task.completed";
        };
        String text = i18n.msg(lang, key, payload.getTaskId());
        String callback = BotKeyboards.RANGE_AGAIN + payload.getTaskId();
        if (type == StatsEventType.EXPORT_FAILED && !delivered && payload.getSubscriptionId() == null
                && callback.getBytes(StandardCharsets.UTF_8).length <= 64) {
            var choose = InlineKeyboardButton.builder().text(i18n.msg(lang, "bot.button.choose_period"))
                    .callbackData(callback).build();
            return new BotTerminalMessage(text,
                    InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(choose)).build());
        }
        return new BotTerminalMessage(text, null);
    }
}
