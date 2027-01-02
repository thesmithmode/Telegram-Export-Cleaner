package com.tcleaner.api;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token="})
@Import(ApiErrorWriterTest.ServletConfig.class)
class ApiErrorWriterTest {
    @Value("${local.server.port}")
    private int port;

    @TestConfiguration(proxyBeanMethods = false)
    static class ServletConfig {
        @Bean
        ServletRegistrationBean<HttpServlet> errorWriterServlet() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    ApiErrorWriter.writeJson(response, Integer.parseInt(request.getParameter("status")),
                            request.getParameter("code"), request.getParameter("message"));
                }
            }, "/test-api-error-writer");
        }
    }

    private HttpResponse<String> write(int status, String code, String message) throws Exception {
        StringBuilder query = new StringBuilder("status=").append(status);
        if (code != null) query.append("&code=").append(URLEncoder.encode(code, StandardCharsets.UTF_8));
        if (message != null) query.append("&message=").append(URLEncoder.encode(message, StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/test-api-error-writer?" + query))
                .timeout(Duration.ofSeconds(20)).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    private void assertResponse(HttpResponse<String> response, int status, String body) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type"))
                .contains("application/json;charset=UTF-8");
        assertThat(response.body()).isEqualTo(body);
    }

    @Test
    void writesJsonWithEscapedCharacters() throws Exception {
        assertResponse(write(400, "bad\"code", "line1\nline2\rline3\tend\\tail"), 400,
                "{\"code\":\"bad\\\"code\",\"message\":\"line1\\nline2\\rline3\\tend\\\\tail\"}");
    }

    @Test
    void writesJsonWithNullCodeAndMessage() throws Exception {
        assertResponse(write(400, null, null), 400, "{\"code\":null,\"message\":null}");
    }

    @Test
    void writesJsonWithPartialNullValues() throws Exception {
        assertResponse(write(400, null, "only-message"), 400,
                "{\"code\":null,\"message\":\"only-message\"}");
        assertResponse(write(400, "only-code", null), 400,
                "{\"code\":\"only-code\",\"message\":null}");
    }

    @Test
    void writesJsonWithNonAsciiCharacters() throws Exception {
        assertResponse(write(500, "ошибка", "emoji 🤖 and accented é"), 500,
                "{\"code\":\"ошибка\",\"message\":\"emoji 🤖 and accented é\"}");
    }
}
