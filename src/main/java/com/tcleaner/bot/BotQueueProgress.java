package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

record BotQueueProgress(String text, InlineKeyboardMarkup keyboard) {
    static BotQueueProgress render(BotI18n i18n, BotLanguage lang, String taskId,
                                   int position, int total, String cancelButtonText, String positionBucket) {
        String text = positionBucket != null
                ? i18n.msg(lang, "bot.queue.worker_position_bucket", positionBucket)
                : position == 0
                    ? i18n.msg(lang, "bot.queue.worker_started")
                    : i18n.msg(lang, "bot.queue.worker_position", Integer.toString(position), Integer.toString(total));
        InlineKeyboardMarkup keyboard = null;
        if (cancelButtonText != null && !cancelButtonText.isBlank()) {
            keyboard = InlineKeyboardMarkup.builder()
                    .keyboardRow(new InlineKeyboardRow(InlineKeyboardButton.builder()
                            .text(i18n.msg(lang, "bot.button.cancel_export"))
                            .callbackData(ExportBot.CB_CANCEL_EXPORT + ":" + taskId)
                            .build()))
                    .build();
        }
        return new BotQueueProgress(text, keyboard);
    }
}
