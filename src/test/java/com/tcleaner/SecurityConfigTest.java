package com.tcleaner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token="})
@DisplayName("SecurityConfig")
class SecurityConfigTest {

    @Value("${local.server.port}")
    private int port;

    private HttpResponse<String> health() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health"))
                .GET().build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }


    @Nested
    @DisplayName("Публичные endpoints")
    class PublicEndpointsTests {

        @Test
        @DisplayName("Health endpoint доступен без аутентификации")
        void healthIsPublic() throws Exception {
            assertThat(health().statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("/api/health должен вернуть JSON")
        void healthReturnsJson() throws Exception {
            var response = health();
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        }
    }


    @Nested
    @DisplayName("Заголовки безопасности")
    class SecurityHeadersTests {

        @Test
        @DisplayName("должен присутствовать заголовок X-Frame-Options")
        void shouldHaveXFrameOptionsHeader() throws Exception {
            assertThat(health().headers().firstValue("X-Frame-Options")).isPresent();
        }

        @Test
        @DisplayName("X-Frame-Options должен быть DENY")
        void xFrameOptionsShouldBeDeny() throws Exception {
            assertThat(health().headers().firstValue("X-Frame-Options")).contains("DENY");
        }

        @Test
        @DisplayName("должен присутствовать Content-Security-Policy заголовок")
        void shouldHaveContentSecurityPolicy() throws Exception {
            assertThat(health().headers().firstValue("Content-Security-Policy")).isPresent();
        }

        @Test
        @DisplayName("CSP должен быть strict (default-src 'none')")
        void cspShouldBeStrict() throws Exception {
            assertThat(health().headers().firstValue("Content-Security-Policy").orElseThrow())
                    .contains("default-src 'none'");
        }

        @Test
        @DisplayName("должен присутствовать X-Content-Type-Options")
        void shouldHaveXContentTypeOptions() throws Exception {
            assertThat(health().headers().firstValue("X-Content-Type-Options")).isPresent();
        }

        @Test
        @DisplayName("X-Content-Type-Options должен быть nosniff")
        void xContentTypeShouldBeNosniff() throws Exception {
            assertThat(health().headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        }
    }

    @Nested
    @DisplayName("Session management")
    class SessionManagementTests {

        @Test
        @DisplayName("API должен быть stateless")
        void apiShouldBeStateless() throws Exception {
            assertThat(health().headers().allValues("Set-Cookie"))
                    .noneMatch(cookie -> cookie.matches("(?i)^JSESSIONID=.*"));
        }
    }
}
