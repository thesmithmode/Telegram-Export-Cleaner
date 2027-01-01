package com.tcleaner.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "server.servlet.context-path=/example",
                "telegram.bot.token=", "api.key=secret-key"})
class ApiKeyFilterTest {
    @Value("${local.server.port}")
    private int port;
    private Logger logger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachLogs() {
        logger = (Logger) LoggerFactory.getLogger(ApiKeyFilter.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachLogs() {
        logger.detachAppender(appender);
        appender.stop();
    }

    private HttpResponse<String> request(String path, String key) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example" + path))
                .header("Content-Type", "multipart/form-data; boundary=synthetic-boundary")
                .POST(HttpRequest.BodyPublishers.ofString("--synthetic-boundary--\r\n"));
        if (key != null) builder.header("X-API-Key", key);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void validKeyReachesController() throws Exception {
        var response = request("/api/convert", "secret-key");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).doesNotContain("invalid_api_key");
        assertThat(appender.list).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-key", "x", "SECRET-KEY"})
    void invalidKeysAreRejected(String key) throws Exception {
        var response = request("/api/convert", key);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).contains("application/json"));
        assertThat(response.body()).contains("\"code\":\"invalid_api_key\"", "\"message\":\"Invalid API Key\"");
    }

    @Test
    void missingKeyUnderApplicationContextIsRejected() throws Exception {
        assertThat(request("/api/convert", null).statusCode()).isEqualTo(401);
    }

    @Test
    void healthAndNonApiPathsBypassFilter() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example/api/health")).GET().build();
            assertThat(client.send(health, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            var page = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/example/index.html")).GET().build();
            assertThat(client.send(page, HttpResponse.BodyHandlers.ofString()).statusCode()).isNotEqualTo(401);
        }
        assertThat(appender.list).isEmpty();
    }

    @Test
    void emptyKeyFailsFast() {
        assertThatThrownBy(() -> new ApiKeyFilter("")).isInstanceOf(IllegalStateException.class).hasMessageContaining("JAVA_API_KEY");
        assertThatThrownBy(() -> new ApiKeyFilter(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failedAttemptsLogPathAndHeaderPresenceWithoutKey() throws Exception {
        String secret = "super-secret-attacker-guess-abc123xyz";
        assertThat(request("/api/convert", secret).statusCode()).isEqualTo(401);
        assertThat(request("/api/convert", null).statusCode()).isEqualTo(401);
        var warns = appender.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
        assertThat(warns).hasSize(2);
        assertThat(warns.get(0).getFormattedMessage()).contains("/example/api/convert", "header_present=true");
        assertThat(warns.get(1).getFormattedMessage()).contains("/example/api/convert", "header_present=false");
        for (var event : appender.list) {
            assertThat(event.getFormattedMessage()).doesNotContain(secret, "secret-key");
            for (Object arg : event.getArgumentArray() == null ? new Object[0] : event.getArgumentArray()) {
                assertThat(String.valueOf(arg)).doesNotContain(secret, "secret-key");
            }
        }
    }
}
