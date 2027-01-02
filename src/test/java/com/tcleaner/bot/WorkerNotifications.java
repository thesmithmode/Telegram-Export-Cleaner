package com.tcleaner.bot;

@org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
public class WorkerNotifications {
    @org.springframework.context.annotation.Bean(destroyMethod = "close")
    java.net.ServerSocket telegramEndpoint() throws java.io.IOException {
        var socket = new java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"));
        socket.setSoTimeout(8000);
        return socket;
    }

    @org.springframework.context.annotation.Bean
    OwnerAlerts alerts(BotMessenger messenger, org.springframework.jdbc.core.JdbcTemplate db) {
        return new OwnerAlerts(messenger, db, 0, "");
    }

    @org.springframework.context.annotation.Bean
    BotExportStatusNotifier notifier(ExportJobProducer producer, BotMessenger messenger, BotI18n i18n,
                                     com.tcleaner.dashboard.service.ingestion.BotUserUpserter users) {
        return new BotExportStatusNotifier(producer, messenger, i18n, users);
    }

    @org.springframework.context.annotation.Bean
    BotMessenger messenger(java.net.ServerSocket socket, org.springframework.data.redis.core.StringRedisTemplate redis) {
        var sdk = new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                new okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false)
                        .callTimeout(java.time.Duration.ofSeconds(5)).build(), "123456:LOCAL_TEST",
                new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", socket.getLocalPort(), false));
        return new BotMessenger(sdk, "123456:LOCAL_TEST", redis);
    }
}
