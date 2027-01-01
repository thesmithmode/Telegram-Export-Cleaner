package com.tcleaner.dashboard.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.dashboard.auth.telegram.MiniAppLoginConfig;
import org.springframework.context.annotation.Import;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
        "spring.data.redis.host=${TEC_TEST_REDIS_HOST}",
        "spring.data.redis.port=${TEC_TEST_REDIS_PORT}",
        "spring.data.redis.database=13",
        "server.address=127.0.0.1", "telegram.bot.token="})
@Import(MiniAppLoginConfig.class)
class DashboardApiCacheHeadersFilterTest {

    @Value("${local.server.port}")
    private int port;

    private HttpResponse<Void> get(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.discarding());
        }
    }

    private void assertApiHeaders(String path) throws Exception {
        var response = get(path);
        assertEquals(302, response.statusCode());
        assertPrivateHeaders(response);
        assertEquals("/dashboard/login", URI.create(response.headers().firstValue("Location").orElseThrow()).getPath());
    }

    private void assertPrivateHeaders(HttpResponse<?> response) {
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("no-cache", response.headers().firstValue("Pragma").orElseThrow());
        assertEquals("0", response.headers().firstValue("Expires").orElseThrow());
    }

    @Test
    void signedInProfileIsNeverCached() throws Exception {
        String base = "http://127.0.0.1:" + port + "/dashboard";
        String data = MiniAppLoginConfig.ownerInitData();
        var login = HttpRequest.newBuilder(URI.create(base + "/login/telegram"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("initData=" + URLEncoder.encode(data, StandardCharsets.UTF_8)))
                .build();
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            var redirect = client.send(login, HttpResponse.BodyHandlers.discarding());
            assertEquals(302, redirect.statusCode());
            assertEquals("/dashboard/overview", URI.create(redirect.headers().firstValue("Location").orElseThrow()).getPath());
            var profile = HttpRequest.newBuilder(URI.create(base + "/api/me")).GET().build();
            var response = client.send(profile, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("ADMIN", new ObjectMapper().readTree(response.body()).path("role").asText());
            assertPrivateHeaders(response);
        }
    }

    private void assertDefaultSecurityHeaders(String path, int status) throws Exception {
        var response = get(path);
        assertEquals(status, response.statusCode());
        assertEquals("no-cache, no-store, max-age=0, must-revalidate",
                response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("no-cache", response.headers().firstValue("Pragma").orElseThrow());
        assertEquals("0", response.headers().firstValue("Expires").orElseThrow());
    }

    @Test
    void dashboardApiRequestGetsNoStoreHeaders() throws Exception {
        assertApiHeaders("/dashboard/api/me");
    }

    @Test
    void meStatsRequestGetsNoStoreHeaders() throws Exception {
        assertApiHeaders("/dashboard/api/me/overview");
    }

    @Test
    void statsRequestGetsNoStoreHeaders() throws Exception {
        assertApiHeaders("/dashboard/api/stats/overview");
    }

    @Test
    void nonDashboardApiBypassesHeaders() throws Exception {
        assertDefaultSecurityHeaders("/dashboard/overview", 302);
    }

    @Test
    void staticAssetsBypassHeaders() throws Exception {
        assertDefaultSecurityHeaders("/dashboard/js/app.js", 200);
    }

    @Test
    void apiInternalBypassHeaders() throws Exception {
        assertDefaultSecurityHeaders("/api/convert", 401);
    }
}
