package com.tcleaner.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "server.servlet.context-path=/example",
                "telegram.bot.token=", "api.key=secret-key"})
class ConversionContractTest {
    @Value("${local.server.port}")
    private int port;

    private HttpResponse<String> post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example/api/" + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-API-Key", "secret-key")
                .header("Content-Type", "multipart/form-data; boundary=export-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body + "--export-boundary--\r\n")).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> convert(String json) throws Exception {
        return post("convert", "--export-boundary\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"result.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n" + json + "\r\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "{\"messages\":false}", "{\"messages\":[]} junk",
            "{\"messages\":[]}{}", "{\"messages\":[{\"date\":\"2026-02-01T10:00:00\",\"text\":\"partial\"},"})
    void rejectsMalformedInputBeforeStartingTheResponse(String json) throws Exception {
        assertThat(convert(json).statusCode()).isEqualTo(400);
    }

    @Test
    void emptyPublicExportHasNoWorkerTrailer() throws Exception {
        var response = convert("{\"messages\":[]}");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
    }

    @Test
    void missingFileIsAValidationError() throws Exception {
        assertThat(post("convert", "").statusCode()).isEqualTo(400);
    }

    @Test
    void missingNotifierPreservesServiceUnavailable() throws Exception {
        var response = post("worker/queue-position?taskId=export_1&userId=123&chatId=123"
                + "&messageId=45&position=0&total=1", "");
        assertThat(response.statusCode()).isEqualTo(503);
    }
}
