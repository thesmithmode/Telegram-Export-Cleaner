package com.tcleaner.bot;

import java.io.IOException;
import java.io.Serializable;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okio.BufferedSink;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;
import org.telegram.telegrambots.meta.api.methods.botapimethods.BotApiMethod;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

/** Shares the connection pool while limiting each interactive HTTP call separately. */
final class DeadlineTelegramClient extends OkHttpTelegramClient {
    private final OkHttpClient singleAttemptHttp;
    private final OkHttpTelegramClient singleAttempt;
    private final String token;
    private final TelegramUrl url;

    DeadlineTelegramClient(OkHttpClient http, String token, TelegramUrl url) {
        super(http, token, url);
        // OkHttp can replay a POST on 408 or 503 Retry-After: 0 before the bot
        // sees the response. Only the bot may authorize another attempt.
        singleAttemptHttp = http.newBuilder().addInterceptor(chain -> {
            var request = chain.request();
            var body = request.body();
            if (body == null) return chain.proceed(request);
            return chain.proceed(request.newBuilder().method(request.method(), oneShot(body)).build());
        }).build();
        singleAttempt = new OkHttpTelegramClient(singleAttemptHttp, token, url);
        this.token = token;
        this.url = url;
    }

    static RequestBody oneShot(RequestBody body) {
        return new RequestBody() {
            @Override public MediaType contentType() { return body.contentType(); }
            @Override public long contentLength() throws IOException { return body.contentLength(); }
            @Override public void writeTo(BufferedSink sink) throws IOException { body.writeTo(sink); }
            @Override public boolean isOneShot() { return true; }
        };
    }

    <T extends Serializable> T executeOnce(BotApiMethod<T> method) throws TelegramApiException {
        return singleAttempt.execute(method);
    }

    static <T> T awaitUntil(Future<T> operation, long deadline) throws TelegramApiException {
        try {
            return operation.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof TelegramApiException api) throw api;
            throw new TelegramApiException("Interactive Bot API request failed", failed.getCause());
        } catch (InterruptedException interrupted) {
            operation.cancel(true);
            Thread.currentThread().interrupt();
            throw new TelegramApiException("Interactive Bot API request interrupted", interrupted);
        } catch (TimeoutException expired) {
            operation.cancel(true);
            throw new TelegramApiException("Interactive Bot API deadline expired", expired);
        }
    }

    <T extends Serializable> T executeWithin(BotApiMethod<T> method, long deadline) throws TelegramApiException {
        // Isolate cancellation from unrelated requests. DNS can outlive OkHttp's callTimeout.
        var dispatcher = new okhttp3.Dispatcher();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TelegramApiException("Interactive Bot API deadline expired");
        var limited = singleAttemptHttp.newBuilder().dispatcher(dispatcher)
                .callTimeout(Duration.ofNanos(remaining)).build();
        try {
            var client = new OkHttpTelegramClient(limited, token, url);
            return awaitUntil(client.executeAsync(method), deadline);
        } finally {
            dispatcher.cancelAll();
            dispatcher.executorService().shutdown();
        }
    }
}
