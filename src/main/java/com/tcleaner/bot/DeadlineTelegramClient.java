package com.tcleaner.bot;

import java.io.Serializable;
import java.time.Duration;
import okhttp3.OkHttpClient;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

/** Shares the connection pool while limiting each interactive HTTP call separately. */
final class DeadlineTelegramClient extends OkHttpTelegramClient {
    private final OkHttpClient http;
    private final String token;
    private final TelegramUrl url;

    DeadlineTelegramClient(OkHttpClient http, String token, TelegramUrl url) {
        super(http, token, url);
        this.http = http;
        this.token = token;
        this.url = url;
    }

    <T extends Serializable> T executeWithin(BotApiMethod<T> method, Duration timeout) throws TelegramApiException {
        // The library enqueues calls, and OkHttp starts callTimeout only when a
        // dispatcher thread runs them. Do not queue behind unrelated requests.
        var dispatcher = new okhttp3.Dispatcher();
        var limited = http.newBuilder().dispatcher(dispatcher).callTimeout(timeout).build();
        try {
            return new OkHttpTelegramClient(limited, token, url).execute(method);
        } finally {
            dispatcher.executorService().shutdown();
        }
    }
}
