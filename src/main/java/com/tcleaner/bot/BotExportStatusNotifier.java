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

    @org.springframework.beans.factory.annotation.Autowired private OwnerAlerts ownerAlerts;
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
        // Account transitions already notify the owner once per outage.
        if (type == StatsEventType.EXPORT_FAILED && ownerAlerts != null && !"Maintenance".equals(payload.getError())) {
            ownerAlerts.exportFailed(payload.getBotUserId(), payload.getError());
        }
        if (resolveMessage(payload) == null) {
            return;
        }

        messenger.withTaskMessageLock(payload.getTaskId(), () -> {
            // Cancellation can replace the reference while this event waits behind a progress edit.
            var message = resolveMessage(payload);
            if (message == null) {
                return;
            }
            long userId = payload.getBotUserId() == null ? message.chatId() : payload.getBotUserId();
            if (type == StatsEventType.EXPORT_FAILED
                    && jobProducer.isFailureNoticePending(payload.getTaskId(), message.chatId())) {
                throw new IllegalStateException("Waiting for worker failure notice");
            }
            // The delivered file already has a localized caption and the recap button.
            // Only retire the bot's own progress card. Keep the edit fallback on failure.
            boolean delivered = switch (type) {
                case EXPORT_COMPLETED -> payload.getMessagesCount() != null && (payload.getMessagesCount() > 0
                        || payload.getMessagesCount() == 0 && "bot".equals(payload.getSource()));
                case EXPORT_FAILED -> jobProducer.hasFailureNotice(payload.getTaskId(), message.chatId());
                default -> false;
            };
            if (delivered && userId == message.chatId() && messenger.deleteSensitiveMessage(userId, message.messageId())) {
                return;
            }
            BotLanguage lang = userUpserter.resolveLanguage(userId);
            String messageKey = switch (type) {
                case EXPORT_CANCELLED -> "bot.cancel.ok";
                case EXPORT_FAILED -> delivered ? "bot.task.status_sent" : "bot.task.failed";
                default -> "bot.task.completed";
            };
            String text = i18n.msg(lang, messageKey, payload.getTaskId());
            BotMessenger.EditOutcome outcome;
            String callback = BotKeyboards.RANGE_AGAIN + payload.getTaskId();
            if (type == StatsEventType.EXPORT_FAILED && !delivered && payload.getSubscriptionId() == null
                    && callback.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64) {
                var choose = InlineKeyboardButton.builder().text(i18n.msg(lang, "bot.button.choose_period"))
                        .callbackData(callback).build();
                var keyboard = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(choose)).build();
                outcome = messenger.tryEditMessageWithOutcome(message.chatId(), message.messageId(), text, keyboard);
            } else {
                outcome = messenger.tryEditMessageWithoutKeyboardWithOutcome(message.chatId(), message.messageId(), text);
            }
            if (outcome == BotMessenger.EditOutcome.RETRYABLE_FAILURE) {
                throw new IllegalStateException("Temporary Telegram failure while editing terminal status");
            }
            if (outcome == BotMessenger.EditOutcome.PERMANENT_FAILURE) {
                log.warn("Cannot update Telegram message for terminal task {} (chat={}, message={})",
                        payload.getTaskId(), message.chatId(), message.messageId());
            }
        });
    }

    private ExportJobProducer.QueueMessageRef resolveMessage(StatsEventPayload payload) {
        String taskId = payload.getTaskId();
        var message = jobProducer.getQueueMessageRef(taskId);
        if (message != null || Boolean.TRUE.equals(payload.getQueueMessageRefFinal())) {
            return message;
        }
        // Some worker failures and older events carry an owner but no source.
        if (payload.getSubscriptionId() != null || "subscription".equals(payload.getSource())
                || "api".equals(payload.getSource())
                || (payload.getBotUserId() == null && !"bot".equals(payload.getSource())
                    && payload.getType() != StatsEventType.EXPORT_CANCELLED)) {
            return null;
        }
        if (!jobProducer.isQueueMessageRefFinal(taskId)) {
            throw new IllegalStateException("Waiting for queue message for terminal task " + taskId);
        }
        // The atomic store may have published both the reference and the final marker
        // since the initial read. Re-read once so a fast worker cannot lose its edit.
        return jobProducer.getQueueMessageRef(taskId);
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
