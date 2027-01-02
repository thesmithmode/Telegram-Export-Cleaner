package com.tcleaner.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.nio.file.Path;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
class IdempotencyKeyFilterIntegrationTest {
    @Value("${local.server.port}") private int port;
    @Autowired private StringRedisTemplate redis;
    private final Set<String> ownedKeys = new LinkedHashSet<>();

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> requiredEnv("TEC_TEST_REDIS_HOST"));
        registry.add("spring.data.redis.port", () -> requiredEnv("TEC_TEST_REDIS_PORT"));
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }

    @AfterEach
    void cleanUp() {
        if (!ownedKeys.isEmpty()) redis.delete(ownedKeys);
    }

    private String key() {
        String key = "integ_" + UUID.randomUUID().toString().replace("-", "");
        ownedKeys.add(IdempotencyKeyFilter.KEY_PREFIX + "/api/convert:" + key);
        return key;
    }

    private HttpResponse<String> convert(String key, boolean valid) throws Exception {
        String body = "--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"result.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n" + (valid ? "{\"messages\":[]}" : "{}")
                + "\r\n--boundary--\r\n";
        String query = valid ? "" : "?startDate=invalid-date";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/convert" + query))
                .timeout(Duration.ofSeconds(20)).header("X-API-Key", "test-api-key")
                .header("Idempotency-Key", key).header("Content-Type", "multipart/form-data; boundary=boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void firstRequestPasses() throws Exception {
        assertThat(convert(key(), true).statusCode()).isEqualTo(200);
    }

    @Test
    void definitiveBadRequestReleasesTheReservationForACorrectedRequest() throws Exception {
        String key = key();
        assertThat(convert(key, false).statusCode()).isEqualTo(400);
        String redisKey = IdempotencyKeyFilter.KEY_PREFIX + "/api/convert:" + key;
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(redis.hasKey(redisKey)).isFalse());
        assertThat(convert(key, true).statusCode()).isEqualTo(200);
    }

    @Test
    void duplicateRequestReturns409() throws Exception {
        String key = key();
        assertThat(convert(key, true).statusCode()).isEqualTo(200);
        var duplicate = convert(key, true);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(duplicate.body()).contains("duplicate_request");
    }

    @Test
    void setIfAbsentIsAtomic() throws Exception {
        String key = key();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Integer> request = () -> {
                start.await(10, TimeUnit.SECONDS);
                return convert(key, true).statusCode();
            };
            var first = pool.submit(request);
            var second = pool.submit(request);
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        }
    }

    @Test
    void invalidKeyDoesNotReserveRedisEntry() throws Exception {
        String invalid = key() + "!";
        String entry = IdempotencyKeyFilter.KEY_PREFIX + "/api/convert:" + invalid;
        ownedKeys.add(entry);
        var rejected = convert(invalid, true);
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(rejected.body()).contains("invalid_idempotency_key");
        assertThat(redis.hasKey(entry)).isFalse();
    }

    @Test
    void successfulRequestReservesKeyForOneDay() throws Exception {
        String key = key();
        long start = System.nanoTime();
        assertThat(convert(key, true).statusCode()).isEqualTo(200);
        long remaining = redis.getExpire(IdempotencyKeyFilter.KEY_PREFIX + "/api/convert:" + key, TimeUnit.SECONDS);
        long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertThat(remaining).isBetween(86400L - elapsed - 1, 86400L);
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key",
                "api.idempotency.fail-open=false", "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.connect-timeout=1s", "spring.data.redis.timeout=1s"})
class IdempotencyKeyFilterUnavailableIntegrationTest {
    @Value("${local.server.port}") private int port;

    @DynamicPropertySource
    static void unavailableRedis(DynamicPropertyRegistry registry) throws Exception {
        try (var socket = new ServerSocket(0)) {
            int unusedPort = socket.getLocalPort();
            registry.add("spring.data.redis.port", () -> unusedPort);
        }
    }

    @Test
    void failClosedReturns503WhenRedisDown() throws Exception {
        String key = "fail_closed_" + UUID.randomUUID().toString().replace("-", "");
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/convert"))
                .timeout(Duration.ofSeconds(20)).header("X-API-Key", "test-api-key")
                .header("Idempotency-Key", key).POST(HttpRequest.BodyPublishers.noBody()).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Retry-After")).contains("5");
            assertThat(response.body()).contains("idempotency_backend_unavailable");
        }
    }
}

class IdempotencyKeyFilterUriIntegrationTest {
    @TempDir Path directory;

    @Test
    void sameKeyDifferentUrisAreIndependent() throws Exception {
        try (var server = new IdempotencyHttpHarness(directory, true, false, false)) {
            String key = server.newKey();
            assertThat(server.request("POST", "/api/convert", key).statusCode()).isEqualTo(200);
            assertThat(server.request("POST", "/dashboard/api/me", key).statusCode()).isEqualTo(200);
            assertThat(server.calls()).isEqualTo(2);
            assertThat(server.redis.hasKey(server.ownedKey("/api/convert", key))).isTrue();
            assertThat(server.redis.hasKey(server.ownedKey("/dashboard/api/me", key))).isTrue();
        }
    }
}
