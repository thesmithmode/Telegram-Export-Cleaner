package com.tcleaner.api;

import com.tcleaner.core.TelegramExporterException;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
@DisplayName("ApiExceptionHandler")
class ApiExceptionHandlerTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private ApiExceptionHandler handler;

    @Autowired
    private ObjectMapper objectMapper;

    private HttpResponse<String> request(String path, boolean post) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("X-API-Key", "test-api-key");
        if (post) {
            String body = "--boundary\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"test.json\"\r\n"
                    + "Content-Type: application/json\r\n\r\n{}\r\n--boundary--\r\n";
            builder.header("Content-Type", "multipart/form-data; boundary=boundary")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.GET();
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> convert(String query) throws Exception {
        return request("/api/convert?" + query, true);
    }

    @Nested
    @DisplayName("Обработка исключений")
    class ExceptionHandlingTests {

        @Test
        @DisplayName("должен вернуть 400 при ошибке парсинга даты")
        void shouldReturn400OnDateParseError() throws Exception {
            assertThat(convert("startDate=invalid-date").statusCode()).isEqualTo(400);
        }

        @Test
        @DisplayName("должен вернуть 400 при IllegalArgumentException")
        void shouldReturn400OnIllegalArgument() throws Exception {
            assertThat(convert("startDate=2024-12-31&endDate=2024-01-01").statusCode()).isEqualTo(400);
        }

        @Test
        @DisplayName("должен вернуть JSON при ошибке")
        void shouldReturnJsonOnError() throws Exception {
            var response = convert("startDate=invalid");
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        }

        @Test
        @DisplayName("должен вернуть 400 при передаче нечислового botUserId (TypeMismatch)")
        void shouldReturn400OnTypeMismatch() throws Exception {
            var response = convert("botUserId=not-a-number");
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(objectMapper.readTree(response.body()).path("message").isNull()).isFalse();
            assertThat(objectMapper.readTree(response.body()).has("message")).isTrue();
        }
    }

    @Nested
    @DisplayName("Формат ошибки")
    class ErrorResponseFormatTests {

        @Test
        @DisplayName("ошибка должна содержать message")
        void shouldIncludeMessage() throws Exception {
            var response = convert("startDate=bad-date");
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(objectMapper.readTree(response.body()).hasNonNull("message")).isTrue();
        }

        @Test
        @DisplayName("ошибка не должна раскрывать type (anti-fingerprinting)")
        void shouldNotIncludeType() throws Exception {
            var response = convert("startDate=bad-date");
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(objectMapper.readTree(response.body()).hasNonNull("type")).isFalse();
        }

        @Test
        @DisplayName("ошибка не должна раскрывать details (anti-fingerprinting)")
        void shouldNotIncludeDetails() throws Exception {
            var response = convert("startDate=bad-date");
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(objectMapper.readTree(response.body()).hasNonNull("details")).isFalse();
        }
    }

    @Nested
    @DisplayName("HTTP статус коды")
    class HttpStatusCodesTests {

        @Test
        @DisplayName("200 при успешной обработке")
        void shouldReturn200OnSuccess() throws Exception {
            assertThat(request("/api/health", false).statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("400 при плохом запросе")
        void shouldReturn400OnBadRequest() throws Exception {
            assertThat(convert("startDate=not-a-date").statusCode()).isEqualTo(400);
        }
    }

    @Nested
    @DisplayName("Прямой вызов хэндлеров (unit)")
    class DirectHandlerTests {

        @Test
        @DisplayName("handleConstraintViolation → 400 + error=validation_failed")
        void handleConstraintViolation_returns400WithValidationFailed() {
            var ex = new ConstraintViolationException(Collections.emptySet());
            var response = handler.handleConstraintViolation(ex);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertNotNull(response.getBody());
            assertEquals("validation_failed", response.getBody().get("error"));
        }

        @Test
        @DisplayName("handleExporterException → 400 + error code из исключения")
        void handleExporterException_returns400WithErrorCode() {
            var ex = new TelegramExporterException("INVALID_FILE", "плохой формат файла");
            var response = handler.handleExporterException(ex);

            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertNotNull(response.getBody());
            assertEquals("INVALID_FILE", response.getBody().get("error"));
            assertEquals("плохой формат файла", response.getBody().get("message"));
        }

        @Test
        @DisplayName("handleGenericException → 500 + generic message без деталей")
        void handleGenericException_returns500WithoutDetails() {
            var ex = new RuntimeException("crash: internal state corrupted");
            var response = handler.handleGenericException(ex);

            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
            assertNotNull(response.getBody());
            assertEquals("Внутренняя ошибка сервера", response.getBody().get("message"));
            assertEquals("InternalError", response.getBody().get("type"));
        }
    }
}
