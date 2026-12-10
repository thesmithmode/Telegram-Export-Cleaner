package com.tcleaner.bot;

import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

/** Updates the task's original message when its worker reports a terminal state. */
@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class BotExportStatusNotifier {

    private static final Logger log = LoggerFactory.getLogger(BotExportStatusNotifier.class);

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
            if (type == StatsEventType.EXPORT_CANCELLED) {
                if (Boolean.TRUE.equals(payload.getQueueMessageRefFinal())
                        || jobProducer.isQueueMessageRefFinal(payload.getTaskId())) {
                    log.warn("No persisted task-message reference remains for cancelled task {}; " +
                                    "continuing cancellation ingestion",
                            payload.getTaskId());
                    return;
                }
                // Keep the stream record pending until the command/callback has
                // stored the message reference; otherwise the final status could
                // be acknowledged before there is a message to update.
                throw new IllegalStateException("No queue message for cancelled task " + payload.getTaskId());
            }
            return;
        }

        if (type == StatsEventType.EXPORT_CANCELLED || type == StatsEventType.EXPORT_COMPLETED) {
            long userId = payload.getBotUserId() == null ? message.chatId() : payload.getBotUserId();
            BotLanguage lang = userUpserter.resolveLanguage(userId);
            String messageKey = type == StatsEventType.EXPORT_CANCELLED
                    ? "bot.cancel.ok" : "bot.task.completed";
            messenger.withTaskMessageLock(payload.getTaskId(), () -> {
                String text = i18n.msg(lang, messageKey, payload.getTaskId());
                if (type == StatsEventType.EXPORT_CANCELLED) {
                    BotMessenger.EditOutcome outcome = messenger.tryEditMessageWithoutKeyboardWithOutcome(
                            message.chatId(), message.messageId(), text);
                    if (outcome == BotMessenger.EditOutcome.RETRYABLE_FAILURE) {
                        throw new IllegalStateException("Temporary Telegram failure while editing cancelled status");
                    }
                    if (outcome == BotMessenger.EditOutcome.PERMANENT_FAILURE) {
                        // The export is already durably cancelled. An uneditable
                        // message cannot recover, so continue to stats ingestion.
                        log.warn("Cannot update Telegram message for cancelled task {} (chat={}, message={}); " +
                                        "proceeding with cancellation ingestion",
                                payload.getTaskId(), message.chatId(), message.messageId());
                    }
                } else {
                    messenger.tryEditMessageWithoutKeyboard(
                            message.chatId(), message.messageId(), text);
                }
            });
        } else {
            messenger.removeInlineKeyboard(message.chatId(), message.messageId());
        }
    }

    /** Queue edits run through the same lock as /cancel and terminal event edits. */
    public void updateQueuePosition(String taskId, long userId, long chatId, int messageId,
                                    int position, int total, String cancelButtonText) {
        updateQueuePosition(taskId, userId, chatId, messageId, position, total, cancelButtonText, null);
    }

    /** Queue buckets deliberately avoid presenting a sampled position as an exact rank. */
    public void updateQueuePosition(String taskId, long userId, long chatId, int messageId,
                                    int position, int total, String cancelButtonText, String positionBucket) {
        messenger.withTaskMessageLock(taskId, () -> {
            if (!jobProducer.isQueueProgressAllowed(userId, taskId, chatId, messageId)) {
                return;
            }
            BotLanguage lang = userUpserter.resolveLanguage(userId);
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
            messenger.editQueuePosition(chatId, messageId, text, keyboard);
        });
    }
}
