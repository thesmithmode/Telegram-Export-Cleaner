package com.tcleaner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "server.servlet.context-path=/example",
                "telegram.bot.token=", "api.key=secret-key"})
@DisplayName("TelegramController")
class TelegramControllerTest {
    @Value("${local.server.port}")
    private int port;

    private HttpResponse<String> convert(String json, String query) throws Exception {
        String body = "--export-boundary\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"test.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n" + json + "\r\n--export-boundary--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example/api/convert" + query))
                .timeout(Duration.ofSeconds(20))
                .header("X-API-Key", "secret-key")
                .header("Content-Type", "multipart/form-data; boundary=export-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void workerLinkModePassesThroughTheConversionEndpoint() throws Exception {
        String json = """
                {"messages":[{"date":"2026-04-04T10:00:00","text":"read the guide",
                  "rendered_text":"read the [guide](https://example.com/guide)"}]}
                """;
        var response = convert(json, "?taskId=worker&preserveLinks=true");
        String expected = "20260404 read the [guide](https://example.com/guide)\n\n##OK##";
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(expected);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(expected.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("Успешный асинхронный стриминг")
    void testSuccessfulStreaming() throws Exception {
        String json = "{\"messages\":[{\"date\":\"2026-04-04T10:00:00\",\"text\":\"Привет\"}]}";
        var response = convert(json, "");
        String expected = "20260404 Привет\n";
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(expected);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(expected.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("Пустой файл возвращает 400")
    void testEmptyFile() throws Exception {
        assertThat(convert("", "").statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("Health check работает")
    void testHealth() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example/api/health"))
                .timeout(Duration.ofSeconds(20)).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"status\":\"UP\"");
        }
    }
}
