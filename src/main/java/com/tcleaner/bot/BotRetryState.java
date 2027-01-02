package com.tcleaner.bot;

import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import java.time.Duration;

final class BotRetryState {
    private final BotApiMethod<?> method;
    private final boolean terminalMessage;
    private boolean retried;

    BotRetryState(BotApiMethod<?> method, boolean terminalMessage) {
        this.method = method;
        this.terminalMessage = terminalMessage;
    }

    Duration retryAfter(TelegramApiRequestException rejected) {
        var parameters = rejected.getParameters();
        Integer seconds = parameters == null ? null : parameters.getRetryAfter();
        if (retried || !Integer.valueOf(429).equals(rejected.getErrorCode())
                || seconds == null || seconds < 1 || seconds > (terminalMessage ? 60 : 5)
                || method instanceof AnswerCallbackQuery) {
            return null;
        }
        retried = true;
        return Duration.ofSeconds(seconds);
    }
}
