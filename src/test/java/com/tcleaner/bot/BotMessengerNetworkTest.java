package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.net.InetSocketAddress;
import java.net.Socket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class BotMessengerNetworkTest {
    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void sensitiveFailuresDoNotLeakCredentialsOrMessage(
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        var secret = "synthetic-credential-and-export-fixture";
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient(secret,
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, secret);
            assertThat(messenger.sendSensitive(42L, secret, null)).isFalse();
            assertThat(messenger.deleteSensitiveMessage(42L, 10)).isFalse();
            assertThat(output.getAll()).doesNotContain(secret);
            assertDoesNotThrow(messenger::resetChatMenuButton);
        }
    }
    @Test
    void failedAiStatusRequestReturnsZeroWithoutResending() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var http = new okhttp3.OkHttpClient.Builder().eventListener(new okhttp3.EventListener() {
            @Override public void callStart(okhttp3.Call call) { calls.incrementAndGet(); }
        }).build();
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient(http, "test-token",
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, "test-token");
            var keyboard = org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.builder()
                    .keyboard(java.util.List.of()).build();
            assertThat(messenger.sendAiStatusGetId(42L, "Position: 2", keyboard)).isZero();
            assertThat(calls).hasValue(1);
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void closedTelegramEndpointDoesNotThrowAndDoesNotConfirmDelivery() throws Exception {
        try (var reserved = new Socket()) {
            reserved.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = new OkHttpTelegramClient("test-token",
                    new TelegramUrl("http", "127.0.0.1", reserved.getLocalPort(), false));
            var messenger = new BotMessenger(client, "test-token");
            assertDoesNotThrow(() -> messenger.send(12L, "delivered"));
            assertThat(messenger.sendGetId(12L, "failed")).isZero();
            assertThat(messenger.sendSensitive(12L, "fixture", null)).isFalse();
            assertThat(messenger.trySend(12345L, "hi")).isFalse();
            assertThat(messenger.getChatInfo("@missing")).isNull();
            assertDoesNotThrow(() -> messenger.answerCallback("stale"));
            assertDoesNotThrow(() -> messenger.editMessage(1L, 99, "t", null));
            var keyboard = org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup.builder()
                    .keyboard(java.util.List.of()).build();
            assertDoesNotThrow(() -> messenger.sendWithKeyboard(1L, "t", keyboard));
            assertThat(messenger.sendWithKeyboardGetId(1L, "t", null)).isZero();
            assertDoesNotThrow(() -> messenger.setMyCommands(
                    java.util.List.of(new org.telegram.telegrambots.meta.api.objects.commands.BotCommand("start", "Старт")), null));
            assertDoesNotThrow(() -> messenger.setAdminChatMenuButton(42L, "https://x.invalid"));
        }
    }
}
