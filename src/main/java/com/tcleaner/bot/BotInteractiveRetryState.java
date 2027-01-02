package com.tcleaner.bot;

import org.telegram.telegrambots.meta.api.methods.AnswerPreCheckoutQuery;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException;

import java.time.Duration;

final class BotInteractiveRetryState {
    private final BotApiMethod<?> method;
    private boolean retried;

    BotInteractiveRetryState(BotApiMethod<?> method) {
        this.method = method;
    }

    Duration requireRetry(TelegramApiRequestException rejected, Duration remaining)
            throws TelegramApiRequestException {
        Duration delay = retryAfter(rejected, remaining);
        if (delay == null) throw rejected;
        return delay;
    }

    Duration retryAfter(TelegramApiRequestException rejected, Duration remaining) {
        var parameters = rejected.getParameters();
        Integer seconds = parameters == null ? null : parameters.getRetryAfter();
        int maxRetryAfter = method instanceof AnswerPreCheckoutQuery ? 2 : 5;
        if (retried || !Integer.valueOf(429).equals(rejected.getErrorCode()) || seconds == null
                || seconds < 1 || seconds > maxRetryAfter
                || remaining.compareTo(Duration.ofSeconds(seconds).plusSeconds(2)) <= 0) {
            return null;
        }
        retried = true;
        return Duration.ofSeconds(seconds);
    }
}
