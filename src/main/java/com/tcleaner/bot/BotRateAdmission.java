package com.tcleaner.bot;

import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.time.Duration;

final class BotRateAdmission {
    static boolean backgroundAllowed(Long delay) {
        return delay != null && delay <= 0;
    }
    private BotRateAdmission() {
    }

    static Duration delay(Long millis, long remainingNanos) throws TelegramApiException {
        if (millis == null || millis <= 0) return null;
        Duration delay = Duration.ofMillis(millis);
        if (delay.toNanos() > remainingNanos) {
            throw new TelegramApiException("Bot API rate-limit admission timed out");
        }
        return delay;
    }

    static void pause(Duration delay) throws TelegramApiException {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TelegramApiException("Bot API rate-limit admission interrupted");
        }
    }
}
