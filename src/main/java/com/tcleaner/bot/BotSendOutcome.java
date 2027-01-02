package com.tcleaner.bot;

import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

final class BotSendOutcome {
    private BotSendOutcome() {
    }

    static BotMessenger.SendOutcome delivery(Message sent) {
        return sent != null ? BotMessenger.SendOutcome.DELIVERED : BotMessenger.SendOutcome.RETRYABLE_FAILURE;
    }

    static boolean isDelivered(BotMessenger.SendOutcome outcome) {
        return outcome == BotMessenger.SendOutcome.DELIVERED;
    }

    static boolean sensitiveDelivery(Message sent) {
        return sent != null;
    }

    static int messageId(Message sent) {
        return sent != null ? sent.getMessageId() : 0;
    }

    static BotMessenger.SendOutcome failure(TelegramApiException exception) {
        if (exception instanceof TelegramApiRequestException requestException) {
            Integer status = requestException.getErrorCode();
            if (Integer.valueOf(403).equals(status)) {
                return BotMessenger.SendOutcome.RECIPIENT_UNREACHABLE;
            }
            if (status != null && status >= 400 && status < 500 && status != 429) {
                return BotMessenger.SendOutcome.PERMANENT_FAILURE;
            }
        }
        return BotMessenger.SendOutcome.RETRYABLE_FAILURE;
    }
    static BotMessenger.AnnouncementResult announcementFailure(TelegramApiRequestException rejected) {
        if (Integer.valueOf(429).equals(rejected.getErrorCode())) {
            var params = rejected.getParameters();
            Integer delay = params == null ? null : params.getRetryAfter();
            return new BotMessenger.AnnouncementResult("QUEUED", delay == null ? 60 : Math.max(1, delay));
        }
        Integer status = rejected.getErrorCode();
        return new BotMessenger.AnnouncementResult(status != null && status >= 400 && status < 500
                ? "REJECTED" : "UNKNOWN", 0);
    }
}
