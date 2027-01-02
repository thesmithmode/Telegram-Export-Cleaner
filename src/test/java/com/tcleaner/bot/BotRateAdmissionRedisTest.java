package com.tcleaner.bot;

import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class BotRateAdmissionRedisTest extends ExportJobProducerRedisFixture {
    @Test
    void backgroundQueueEditsDropWhenChatSlotIsBusyAndSendWhenAdmitted() throws Exception {
        String key = "{tec-bot-api}:chat:" + userId;
        var calls = new AtomicInteger();
        var http = new OkHttpClient.Builder().eventListener(new EventListener() {
            @Override public void callStart(okhttp3.Call call) { calls.incrementAndGet(); }
        }).build();
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient(http, "synthetic",
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, "synthetic", redis);
            redis.opsForValue().set(key, "busy", java.time.Duration.ofSeconds(10));
            messenger.editQueuePosition(userId, 3, "busy", null);
            assertThat(calls).hasValue(0);
            redis.delete(key);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() ->
                    !Boolean.TRUE.equals(redis.hasKey("{tec-bot-api}:global"))
                            && !Boolean.TRUE.equals(redis.hasKey("{tec-bot-api}:background")));
            messenger.editQueuePosition(userId, 3, "admitted", null);
            assertThat(calls).hasValue(1);
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive();
            new BotMessenger(client, "synthetic", null).editQueuePosition(userId, 3, "standalone", null);
            assertThat(calls).hasValue(2);
        } finally {
            redis.delete(key);
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }
    @Test
    void sendAndEditUseTheSameRealRedisChatSlot() throws Exception {
        String chat = Long.toString(userId);
        String key = "{tec-bot-api}:chat:" + chat;
        var calls = new AtomicInteger();
        var http = new OkHttpClient.Builder().eventListener(new EventListener() {
            @Override public void callStart(okhttp3.Call call) { calls.incrementAndGet(); }
        }).build();
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient(http, "synthetic",
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, "synthetic", redis);
            assertThat(messenger.sendGetId(userId, "fixture")).isZero();
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive();
            redis.delete(key);
            assertThat(messenger.tryEditMessage(userId, 31, "edited", null)).isFalse();
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive();
            assertThat(calls).hasValue(2);
            messenger.awaitBotApiSlot(chat);
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS)).isPositive();
        } finally {
            redis.delete(key);
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }
}
