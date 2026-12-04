package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;

/** Updates the task's original message when its worker reports a terminal state. */
@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotExportStatusNotifier {

    private final ExportJobProducer jobProducer;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotUserUpserter userUpserter;

    public BotExportStatusNotifier(ExportJobProducer jobProducer, BotMessenger messenger,
                                   BotI18n i18n, BotUserUpserter userUpserter) {
        this.jobProducer = jobProducer;
        this.messenger = messenger;
        this.i18n = i18n;
        this.userUpserter = userUpserter;
    }

    public void handle(StatsEventPayload payload) {
        StatsEventType type = payload.getType();
        if (type != StatsEventType.EXPORT_CANCELLED
                && type != StatsEventType.EXPORT_COMPLETED
                && type != StatsEventType.EXPORT_FAILED) {
            return;
        }
        if (payload.getTaskId() == null || payload.getTaskId().isBlank()) {
            return;
        }
        ExportJobProducer.QueueMessageRef message = jobProducer.getQueueMessageRef(payload.getTaskId());
        if (message == null) {
            return;
        }

        if (type == StatsEventType.EXPORT_CANCELLED || type == StatsEventType.EXPORT_COMPLETED) {
            long userId = payload.getBotUserId() == null ? message.chatId() : payload.getBotUserId();
            BotLanguage lang = userUpserter.resolveLanguage(userId);
            String messageKey = type == StatsEventType.EXPORT_CANCELLED
                    ? "bot.cancel.ok" : "bot.task.completed";
            messenger.editMessageWithoutKeyboard(message.chatId(), message.messageId(),
                    i18n.msg(lang, messageKey, payload.getTaskId()));
        } else {
            messenger.removeInlineKeyboard(message.chatId(), message.messageId());
        }
    }
}
