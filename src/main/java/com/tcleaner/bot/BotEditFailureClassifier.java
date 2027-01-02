package com.tcleaner.bot;

import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import java.util.Locale;

final class BotEditFailureClassifier {
    static boolean cleanupResult(java.io.Serializable result, TelegramApiException failure) {
        return failure == null ? result != null : isPermanentEditRejection(failure);
    }
    private BotEditFailureClassifier() {
    }

    static BotMessenger.EditOutcome classify(TelegramApiException exception) {
        if (isAlreadyApplied(exception)) {
            return BotMessenger.EditOutcome.UPDATED;
        }
        return isPermanentEditRejection(exception)
                ? BotMessenger.EditOutcome.PERMANENT_FAILURE : BotMessenger.EditOutcome.RETRYABLE_FAILURE;
    }

    static boolean isAlreadyApplied(Exception exception) {
        return exception.getMessage() != null
                && exception.getMessage().toLowerCase(Locale.ROOT).contains("message is not modified");
    }

    static boolean sensitiveEditResult(Exception failure) {
        return failure == null || isAlreadyApplied(failure);
    }

    static boolean isPermanentEditRejection(TelegramApiException exception) {
        if (!(exception instanceof TelegramApiRequestException requestException)) {
            return false;
        }
        Integer errorCode = requestException.getErrorCode();
        return errorCode != null && errorCode >= 400 && errorCode < 500 && errorCode != 429;
    }
}
