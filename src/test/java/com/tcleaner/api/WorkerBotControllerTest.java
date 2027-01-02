package com.tcleaner.api;

import com.tcleaner.bot.BotExportStatusNotifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key",
                "spring.data.redis.host=${TEC_TEST_REDIS_HOST}", "spring.data.redis.port=${TEC_TEST_REDIS_PORT}",
                "spring.data.redis.database=13"})
@org.springframework.context.annotation.Import(WorkerBotControllerTest.Notifications.class)
class WorkerBotControllerTest {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class Notifications {
        @org.springframework.context.annotation.Bean(destroyMethod = "close")
        java.net.ServerSocket telegramEndpoint() throws java.io.IOException {
            var socket = new java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(8000);
            return socket;
        }

        @org.springframework.context.annotation.Bean
        BotExportStatusNotifier notifier(java.net.ServerSocket socket, com.tcleaner.bot.ExportJobProducer producer,
                                        com.tcleaner.bot.BotI18n i18n,
                                        com.tcleaner.dashboard.service.ingestion.BotUserUpserter users,
                                        org.springframework.data.redis.core.StringRedisTemplate redis) {
            var sdk = new org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient(
                    new okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false)
                            .callTimeout(java.time.Duration.ofSeconds(5)).build(), "123456:LOCAL_TEST",
                    new org.telegram.telegrambots.meta.TelegramUrl("http", "127.0.0.1", socket.getLocalPort(), false));
            var messenger = new com.tcleaner.bot.BotMessenger(sdk, "123456:LOCAL_TEST", redis);
            return new BotExportStatusNotifier(producer, messenger, i18n, users);
        }
    }

    @Value("${local.server.port}") private int port;
    @org.springframework.beans.factory.annotation.Autowired java.net.ServerSocket socket;
    @org.springframework.beans.factory.annotation.Autowired com.tcleaner.bot.BotI18n i18n;
    @org.springframework.beans.factory.annotation.Autowired com.tcleaner.dashboard.service.ingestion.BotUserUpserter users;
    @org.springframework.beans.factory.annotation.Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
    @org.springframework.beans.factory.annotation.Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void forwardsQueueUpdateToSerializedBotNotifier() throws Exception {
        String task = "export_" + java.util.UUID.randomUUID().toString().replace("-", "");
        String active = "active_export:42";
        String ref = "queue_msg:" + task;
        assertThat(redis.opsForValue().setIfAbsent(active, task, java.time.Duration.ofMinutes(1))).isTrue();
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
             var browser = HttpClient.newHttpClient()) {
            redis.opsForValue().set(ref, "123:77", java.time.Duration.ofMinutes(1));
            java.util.concurrent.Callable<String> receive = () -> {
                try (var connection = socket.accept()) {
                    connection.setSoTimeout(5000);
                    var input = connection.getInputStream();
                    var headers = new java.io.ByteArrayOutputStream();
                    int state = 0;
                    while (state < 4) {
                        int b = input.read();
                        if (b < 0) throw new java.io.EOFException();
                        headers.write(b);
                        state = switch (state) { case 0, 2 -> b == '\r' ? state + 1 : 0;
                            default -> b == '\n' ? state + 1 : 0; };
                    }
                    String head = headers.toString(java.nio.charset.StandardCharsets.US_ASCII);
                    var length = java.util.regex.Pattern.compile("(?im)^Content-Length: (\\d+)\\r?$").matcher(head);
                    if (!length.find()) throw new java.io.IOException("Missing Content-Length: " + head);
                    return new String(input.readNBytes(Integer.parseInt(length.group(1))), java.nio.charset.StandardCharsets.UTF_8);
                }
            };
            awaitRateSlot();
            var received = pool.submit(receive);
            String query = "taskId=" + task + "&userId=42&chatId=123&messageId=77&position=6&total=100"
                    + "&cancelButtonText=Cancel%20export&positionBucket=6-10";
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/api/worker/queue-position?" + query)).header("X-API-Key", "test-api-key").POST(HttpRequest.BodyPublishers.noBody()).build();
            assertThat(browser.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
            var sent = json.readTree(received.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(sent.path("chat_id").asText()).isEqualTo("123");
            assertThat(sent.path("message_id").asInt()).isEqualTo(77);
            assertThat(sent.path("text").asText()).contains("6-10");
            var button = sent.path("reply_markup").path("inline_keyboard").get(0).get(0);
            assertThat(button.path("callback_data").asText()).isEqualTo("cancel_export:" + task);
            assertThat(button.path("text").asText()).isEqualTo(i18n.msg(users.resolveLanguage(42L), "bot.button.cancel_export"));
            awaitRateSlot();
            var exact = pool.submit(receive);
            var exactRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/api/worker/queue-position?" + query.replace("&positionBucket=6-10", "")))
                    .header("X-API-Key", "test-api-key").POST(HttpRequest.BodyPublishers.noBody()).build();
            assertThat(browser.send(exactRequest, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
            var exactSent = json.readTree(exact.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(exactSent.path("text").asText()).isEqualTo(i18n.msg(users.resolveLanguage(42L),
                    "bot.queue.worker_position", "6", "100"));
        } finally {
            if (task.equals(redis.opsForValue().get(active))) redis.delete(active);
            redis.delete(ref);
        }
    }

    private void awaitRateSlot() throws InterruptedException {
        long delay = 0;
        for (String key : java.util.List.of("{tec-bot-api}:global", "{tec-bot-api}:chat:123",
                "{tec-bot-api}:background")) {
            Long ttl = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (ttl != null) delay = Math.max(delay, ttl);
        }
        if (delay > 0) Thread.sleep(delay + 20);
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
class WorkerBotControllerUnavailableTest {
    @Value("${local.server.port}") private int port;

    @Test
    void reportsUnavailableWhenBotNotifierIsDisabled() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/worker/queue-position?taskId=export_1&userId=42&chatId=123"
                        + "&messageId=77&position=3&total=10"))
                .header("X-API-Key", "test-api-key")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
        }
    }
}
