package com.tcleaner.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token="})
class IdempotencyKeyFilterSecurityOrderTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void unauthenticatedDashboardRequestDoesNotAllocateRedisState() throws Exception {
        assertNoReservation("/dashboard/api/me/feedback", 403);
    }

    @Test
    void invalidApiKeyRequestDoesNotAllocateRedisState() throws Exception {
        assertNoReservation("/api/convert", 401);
    }

    @Test
    void publicTelegramLoginRequestDoesNotAllocateRedisState() throws Exception {
        assertNoReservation("/dashboard/login/telegram", 400);
    }

    private void assertNoReservation(String path, int expected) throws Exception {
        String key = UUID.randomUUID().toString();
        String redisKey = IdempotencyKeyFilter.KEY_PREFIX + path + ":" + key;
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header(IdempotencyKeyFilter.HEADER, key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (path.equals("/api/convert")) {
            builder.header("X-API-Key", UUID.randomUUID().toString());
        }
        var request = builder.build();
        try (var client = HttpClient.newHttpClient()) {
            assertNull(redis.opsForValue().get(redisKey));
            assertEquals(expected, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertNull(redis.opsForValue().get(redisKey));

            // An early reservation would return 409 even if later cleaned up on rejection.
            String owner = UUID.randomUUID().toString();
            assertEquals(Boolean.TRUE, redis.opsForValue().setIfAbsent(redisKey, owner, Duration.ofMinutes(1)));
            try {
                assertEquals(expected, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
                assertEquals(owner, redis.opsForValue().get(redisKey));
            } finally {
                redis.delete(redisKey);
            }
        }
    }
}
