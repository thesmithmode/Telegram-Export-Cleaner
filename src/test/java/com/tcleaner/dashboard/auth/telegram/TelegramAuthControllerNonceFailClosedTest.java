package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.dashboard.repository.DashboardUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "telegram.bot.token=",
        "spring.data.redis.host=${TEC_TEST_REDIS_HOST}",
        "spring.data.redis.port=${TEC_TEST_REDIS_PORT}",
        "spring.data.redis.database=13"
})
@DirtiesContext
class TelegramAuthControllerNonceFailClosedTest {
    private static final String TOKEN = UUID.randomUUID().toString();
    private static final long NOW = 1_000_100L;

    @TestConfiguration
    static class LoginConfig {
        @Bean
        @Primary
        TelegramMiniAppAuthVerifier loginVerifier() {
            return new TelegramMiniAppAuthVerifier(TOKEN, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired StringRedisTemplate redis;
    @Autowired DashboardUserRepository users;

    @BeforeEach
    void clearUsers() {
        users.deleteAll();
    }

    private String signed(long timestamp) throws Exception {
        return TelegramAuthTestUtils.buildMiniAppInitData(TOKEN, 999L, "Admin", "admin", timestamp);
    }

    private String key(String data) {
        return "tg:nonce:" + TelegramMiniAppLoginData.parse(data).hash();
    }

    private void login(String data, String expected) throws Exception {
        String base = "http://127.0.0.1:" + port + "/dashboard/";
        var request = HttpRequest.newBuilder(URI.create(base + "login/telegram"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("initData=" + URLEncoder.encode(data, StandardCharsets.UTF_8)))
                .build();
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            var result = client.send(request, HttpResponse.BodyHandlers.discarding());
            assertThat(result.statusCode()).isEqualTo(302);
            assertThat(URI.create(base).resolve(result.headers().firstValue("Location").orElseThrow()))
                    .isEqualTo(URI.create(base + expected));
            var profile = HttpRequest.newBuilder(URI.create(base + "api/me")).GET().build();
            var response = client.send(profile, HttpResponse.BodyHandlers.discarding());
            assertThat(response.statusCode()).isEqualTo(expected.equals("overview") ? 200 : 302);
        }
    }

    @Test
    void redisFailureOnNonceCheck_failsClosed_andDoesNotInvokeLogin() throws Exception {
        String data = signed(NOW);
        var factory = (LettuceConnectionFactory) redis.getRequiredConnectionFactory();
        assertThat(redis.hasKey(key(data))).isFalse();
        factory.stop();
        try {
            login(data, "login?error=infra");
            assertThat(users.findByTelegramId(999L)).isEmpty();
        } finally {
            factory.start();
        }
        login(data, "overview");
    }

    @Test
    void successfulNonceSet_proceedsWithLogin() throws Exception {
        String data = signed(NOW);
        login(data, "overview");
        assertThat(redis.opsForValue().get(key(data))).isEqualTo("1");
        assertThat(users.findByTelegramId(999L)).isPresent();
    }

    @Test
    void replayDetected_redirectsInvalid() throws Exception {
        String data = signed(NOW);
        login(data, "overview");
        users.deleteAll();
        login(data, "login?error=invalid");
        assertThat(users.findByTelegramId(999L)).isEmpty();
    }

    @Test
    void equivalentSignaturesClaimSameNonceThroughInclusiveFreshnessWindow() throws Exception {
        String data = signed(NOW + 300);
        String equivalent = data.replaceFirst("hash=[a-f0-9]+",
                "hash=" + TelegramMiniAppLoginData.parse(data).hash().toUpperCase(Locale.ROOT));
        long start = System.nanoTime();
        login(data, "overview");
        long ttl = redis.getExpire(key(data), TimeUnit.MILLISECONDS);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(ttl).isBetween(601_000L - elapsed - 1, 601_000L);
        login(equivalent, "login?error=invalid");
    }
}
