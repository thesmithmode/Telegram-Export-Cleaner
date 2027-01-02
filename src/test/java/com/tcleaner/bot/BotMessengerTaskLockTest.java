package com.tcleaner.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.meta.TelegramUrl;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BotMessengerTaskLockTest {
    @Test
    void actionWithoutATaskIdRunsWithoutRegisteringATaskLock() {
        var client = new OkHttpTelegramClient("test-token", new TelegramUrl("http", "127.0.0.1", 1, false));
        var messenger = new BotMessenger(client, "test-token");
        var calls = new AtomicInteger();
        messenger.withTaskMessageLock(null, calls::incrementAndGet);
        messenger.withTaskMessageLock(" ", calls::incrementAndGet);
        assertEquals(2, calls.get());
    }

    @Test
    void sensitiveDeletionIgnoresInvalidMessageIds() throws Exception {
        try (var listener = java.nio.channels.ServerSocketChannel.open();
             var selector = java.nio.channels.Selector.open()) {
            listener.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
            listener.configureBlocking(false);
            listener.register(selector, java.nio.channels.SelectionKey.OP_ACCEPT);
            int port = ((java.net.InetSocketAddress) listener.getLocalAddress()).getPort();
            var client = new OkHttpTelegramClient("test-token", new TelegramUrl("http", "127.0.0.1", port, false));
            var messenger = new BotMessenger(client, "test-token");
            assertEquals(false, messenger.deleteSensitiveMessage(0, 8));
            assertEquals(false, messenger.deleteSensitiveMessage(12, 0));
            assertEquals(null, listener.accept());
            var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var result = executor.submit(() -> messenger.deleteSensitiveMessage(12, 8));
                assertEquals(1, selector.select(5000));
                try (var connection = listener.accept()) {
                    org.junit.jupiter.api.Assertions.assertNotNull(connection);
                }
                listener.close();
                assertEquals(false, result.get(5, java.util.concurrent.TimeUnit.SECONDS));
            } finally {
                executor.shutdownNow();
            }
        }
    }
}
