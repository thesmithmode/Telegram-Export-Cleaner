package com.tcleaner.api;

import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import com.tcleaner.dashboard.service.ingestion.ExportEventIngestionService;
import com.tcleaner.dashboard.service.stats.StatsPeriod;
import com.tcleaner.dashboard.service.stats.StatsQueryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
@org.springframework.context.annotation.Import(TelegramControllerBytesCountTest.FailureServletConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("TelegramController — bytes counting & stats publish")
class TelegramControllerBytesCountTest {
    private static final String STREAM = "test:controller:bytes:" + UUID.randomUUID();

    @DynamicPropertySource
    static void streamProperties(DynamicPropertyRegistry properties) {
        properties.add("dashboard.stats.stream.key", () -> STREAM);
        properties.add("spring.data.redis.host", () -> requiredEnv("TEC_TEST_REDIS_HOST"));
        properties.add("spring.data.redis.port", () -> requiredEnv("TEC_TEST_REDIS_PORT"));
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }

    @Value("${local.server.port}")
    private int port;
    @Autowired private StringRedisTemplate redis;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ExportEventIngestionService ingestion;
    @Autowired private ExportEventRepository events;
    @Autowired private BotUserRepository users;
    @Autowired private StatsQueryService stats;

    @AfterAll
    void deleteStream() {
        redis.delete(STREAM);
    }

    private HttpResponse<String> convert(String query) throws Exception {
        String body = "--export-boundary\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"result.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n"
                + "{\"messages\":[{\"date\":\"2026-04-04T10:00:00\",\"text\":\"Привет\"}]}\r\n"
                + "--export-boundary--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/convert?" + query))
                .timeout(Duration.ofSeconds(20))
                .header("X-API-Key", "test-api-key")
                .header("Content-Type", "multipart/form-data; boundary=export-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private List<StatsEventPayload> conversionEvents(String task) throws Exception {
        var records = redis.opsForStream().range(STREAM, Range.unbounded());
        if (records == null) return List.of();
        var result = new java.util.ArrayList<StatsEventPayload>();
        for (var record : records) {
            var event = objectMapper.readValue((String) record.getValue().get("payload"), StatsEventPayload.class);
            if (task.equals(event.getTaskId())) result.add(event);
        }
        return result;
    }

    @Test
    @Transactional
    void manualExportFailsWhenTelegramRejectsConvertedFile() throws Exception {
        String task = "manual-delivery-rejected";
        long userId = 987654321L;
        Instant finished = Instant.parse("2026-04-15T12:00:30Z");
        StatsEventPayload started = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(task).botUserId(userId).canonicalChatId("-100987654321")
                .source("bot").ts(finished.minusSeconds(30)).build();
        StatsEventPayload rejected = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED).taskId(task).botUserId(userId)
                .error("Telegram rejected the file").ts(finished).build();
        ingestion.ingest(started);

        var response = convert("taskId=" + task + "&botUserId=" + userId + "&messagesCount=100");
        assertThat(response.statusCode()).isEqualTo(200);
        String exported = "20260404 Привет\n";
        assertThat(response.body()).isEqualTo(exported + "\n##OK##");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(conversionEvents(task)).hasSize(1));
        var conversionEvents = conversionEvents(task);
        assertThat(conversionEvents.getFirst().getBytesCount())
                .isEqualTo((long) exported.getBytes(StandardCharsets.UTF_8).length);
        conversionEvents.forEach(ingestion::ingest);
        ingestion.ingest(rejected);
        ingestion.ingest(started);
        conversionEvents.forEach(ingestion::ingest);
        ingestion.ingest(rejected);

        var event = events.findByTaskId(task).orElseThrow();
        assertThat(event.getStatus()).isEqualTo(ExportStatus.FAILED);
        assertThat(event.getFinishedAt()).isEqualTo(finished);
        assertThat(event.getErrorMessage()).isEqualTo("Telegram rejected the file");
        LocalDate day = LocalDate.parse("2026-04-15");
        assertThat(stats.statusBreakdown(new StatsPeriod(day, day, StatsPeriod.Granularity.DAY), userId))
                .containsOnlyKeys("FAILED").containsEntry("FAILED", 1L);
        var user = users.findById(userId).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isZero();
        assertThat(user.getTotalBytes()).isZero();
        assertThat(conversionEvents).extracting(StatsEventPayload::getType)
                .containsExactly(StatsEventType.EXPORT_BYTES_MEASURED);
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class FailureServletConfig {
        @org.springframework.context.annotation.Bean
        org.springframework.boot.web.servlet.ServletRegistrationBean<jakarta.servlet.http.HttpServlet> failureServlet(
                TelegramController controller) {
            var servlet = new jakarta.servlet.http.HttpServlet() {
                @Override protected void doPost(jakarta.servlet.http.HttpServletRequest request,
                                                jakarta.servlet.http.HttpServletResponse response)
                        throws java.io.IOException {
                    var resolver = new org.springframework.web.multipart.support.StandardServletMultipartResolver();
                    var multipart = resolver.resolveMultipart(request);
                    try {
                        var result = controller.convert(multipart.getFile("file"), null, null, null, null,
                                request.getParameter("taskId"), 42L, null, null, null, false);
                        try (var output = java.nio.file.Files.newOutputStream(java.nio.file.Path.of("/dev/full"))) {
                            result.getBody().writeTo(output);
                        }
                    } finally {
                        resolver.cleanupMultipart(multipart);
                    }
                }
            };
            org.springframework.boot.web.servlet.ServletRegistrationBean<jakarta.servlet.http.HttpServlet> registration =
                    new org.springframework.boot.web.servlet.ServletRegistrationBean<>(servlet, "/api/test-stream-failure");
            registration.setMultipartConfig(new jakarta.servlet.MultipartConfigElement(""));
            return registration;
        }
    }

    @Test
    @DisplayName("POST /api/convert при ошибке стриминга возвращает ответ без sentinel")
    void streamingFailureLeavesOutcomeToWorker() throws Exception {
        long before = redis.opsForStream().size(STREAM);
        String task = "task-fail-" + UUID.randomUUID();
        String body = "--failure-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"result.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n"
                + "{\"messages\":[{\"date\":\"2026-04-04T10:00:00\",\"text\":\"failure\"}]}\r\n"
                + "--failure-boundary--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/test-stream-failure?taskId=" + task))
                .header("X-API-Key", "test-api-key")
                .header("Content-Type", "multipart/form-data; boundary=failure-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).doesNotEndWith("\n##OK##");
        }
        String probe = "probe-" + UUID.randomUUID();
        assertThat(convert("taskId=" + probe).statusCode()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(conversionEvents(probe)).hasSize(1));
        assertThat(conversionEvents(task)).isEmpty();
        assertThat(redis.opsForStream().size(STREAM)).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("POST /api/convert — successful response заканчивается sentinel ##OK##")
    void successfulResponseEndsWithSentinel() throws Exception {
        var response = convert("taskId=sentinel-test");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .as("успешный response должен заканчиваться sentinel — иначе Python считает truncated")
                .endsWith("\n##OK##");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(conversionEvents("sentinel-test")).hasSize(1));
    }
    @Test
    void noPublishWhenNoTaskId() throws Exception {
        assertNoPublish("");
    }

    @Test
    void noPublishWhenBlankTaskId() throws Exception {
        assertNoPublish("taskId=%20%20%20");
    }

    private void assertNoPublish(String query) throws Exception {
        long before = redis.opsForStream().size(STREAM);
        var response = convert(query);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("20260404 Привет\n");

        String probe = "probe-" + UUID.randomUUID();
        assertThat(convert("taskId=" + probe).statusCode()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(conversionEvents(probe)).hasSize(1));
        assertThat(redis.opsForStream().size(STREAM)).isEqualTo(before + 1);
    }

}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
@org.springframework.test.annotation.DirtiesContext
class TelegramControllerPublisherRejectionTest {
    @Value("${local.server.port}") private int port;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("applicationTaskExecutor")
    private org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor;
    @Autowired private io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void publisherExceptionOnBytesMeasuredSwallowed() throws Exception {
        double before = meters.counter("stats.publish.errors").count();
        executor.shutdown();
        String body = "--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"result.json\"\r\n"
                + "Content-Type: application/json\r\n\r\n{\"messages\":[]}\r\n--boundary--\r\n";
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/convert?taskId=task-pub-fail&botUserId=42"))
                .timeout(Duration.ofSeconds(20)).header("X-API-Key", "test-api-key")
                .header("Content-Type", "multipart/form-data; boundary=boundary")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).endsWith("\n##OK##");
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.counter("stats.publish.errors").count()).isEqualTo(before + 1));
    }
}
