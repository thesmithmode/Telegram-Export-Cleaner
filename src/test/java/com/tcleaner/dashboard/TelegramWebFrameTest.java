package com.tcleaner.dashboard;

import com.tcleaner.dashboard.auth.telegram.MiniAppLoginConfig;
import org.springframework.context.annotation.Import;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

// MockMvc does not emit the container's JSESSIONID. Exercise real Tomcat behind a loopback TLS proxy.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.host=${TEC_TEST_REDIS_HOST}",
        "spring.data.redis.port=${TEC_TEST_REDIS_PORT}",
        "spring.data.redis.database=13",
        "server.address=127.0.0.1", "telegram.bot.token=", "server.forward-headers-strategy=NATIVE",
        "server.servlet.session.cookie.path=/dashboard", "server.servlet.session.cookie.same-site=lax"
})
@Import(MiniAppLoginConfig.class)
class TelegramWebFrameTest {
    @Value("${local.server.port}") int port;

    private HttpRequest.Builder request(String path, String dest) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/dashboard/" + path))
                .header("X-Forwarded-Proto", "https").header("Sec-Fetch-Dest", dest);
    }

    private HttpResponse<Void> login(HttpClient client, String dest) throws Exception {
        String data = URLEncoder.encode(MiniAppLoginConfig.ownerInitData(), StandardCharsets.UTF_8);
        var post = request("login/telegram", dest).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("initData=" + data)).build();
        var response = client.send(post, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().firstValue("Location").orElseThrow()).endsWith("/dashboard/overview");
        return response;
    }

    @Test
    void iframeKeepsTheOwnerSessionAcrossDashboardPagesWithOnlyTelegramAllowed() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var cookies = login(client, "iframe").headers().allValues("Set-Cookie");
            assertThat(cookies).anyMatch(s -> s.startsWith("JSESSIONID=") && s.contains("HttpOnly"))
                    .anyMatch(s -> s.startsWith("tg_uid=") && !s.contains("HttpOnly"));
            String header = cookies.stream().map(c -> c.split(";", 2)[0]).collect(Collectors.joining("; "));
            for (String path : new String[]{"overview", "events", "user/42", "users", "chats", "stars", "subscriptions"}) {
                var page = request(path, "iframe").header("Cookie", header).build();
                var response = client.send(page, HttpResponse.BodyHandlers.discarding());
                assertThat(response.statusCode()).as(path).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Security-Policy").orElseThrow())
                        .as(path).endsWith("frame-ancestors 'self' https://web.telegram.org");
                assertThat(response.headers().firstValue("X-Frame-Options")).as(path).isEmpty();
            }
            assertThat(cookies).allSatisfy(c -> assertThat(c)
                    .contains("Secure", "SameSite=None", "Partitioned", "Path=/dashboard"));
            var api = client.send(request("api/stats/recent", "iframe").header("Cookie", header).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertThat(api.statusCode()).isEqualTo(200);
            assertThat(api.headers().firstValue("X-Frame-Options")).contains("DENY");
            assertThat(api.headers().firstValue("Content-Security-Policy").orElseThrow())
                    .endsWith("frame-ancestors 'none'");
        }
    }

    @Test
    void embeddedLogoutRequiresCsrfAndClearsBothPartitionedCookies() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var header = login(client, "iframe").headers().allValues("Set-Cookie").stream()
                    .map(c -> c.split(";", 2)[0]).collect(Collectors.joining("; "));
            var page = request("overview", "iframe").header("Cookie", header).build();
            var response = client.send(page, HttpResponse.BodyHandlers.ofString());
            var csrf = Pattern.compile("<meta name=\"_csrf\" content=\"([^\"]+)\"").matcher(response.body());
            assertThat(csrf.find()).isTrue();
            var logout = request("logout", "iframe").header("Cookie", header).POST(HttpRequest.BodyPublishers.noBody());
            assertThat(client.send(logout.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
            var done = client.send(logout.header("X-CSRF-TOKEN", csrf.group(1)).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertThat(done.statusCode()).isEqualTo(302);
            assertThat(done.headers().allValues("Set-Cookie")).filteredOn(c -> c.contains("Path=/dashboard"))
                    .hasSize(2).allSatisfy(c -> assertThat(c).contains("Partitioned", "SameSite=None")
                            .containsAnyOf("Max-Age=0", "Expires=Thu, 01 Jan 1970"));
            assertThat(client.send(page, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(302);
        }
    }

    @Test
    void topLevelLoginKeepsFirstPartyCookieRestrictions() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            assertThat(login(client, "document").headers().allValues("Set-Cookie")).hasSize(2)
                    .allSatisfy(c -> assertThat(c).contains("Secure", "SameSite=Lax").doesNotContain("Partitioned"));
        }
    }
}
