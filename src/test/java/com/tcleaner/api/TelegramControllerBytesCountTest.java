package com.tcleaner.api;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "telegram.bot.token=", "api.key=test-api-key"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("TelegramController — bytes counting & stats publish")
class TelegramControllerBytesCountTest {
    private static final String STREAM = "test:controller:bytes:" + UUID.randomUUID();

    @DynamicPropertySource
    static void streamProperties(DynamicPropertyRegistry properties) {
        properties.add("dashboard.stats.stream.key", () -> STREAM);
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
}

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
class TelegramControllerBytesCountMockTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean private TelegramExporter mockExporter;
    @MockitoBean private StatsStreamPublisher statsPublisher;

    @Test
    @DisplayName("POST /api/convert без taskId — publish не вызывается")
    void noPublishWhenNoTaskId() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json",
                "{\"messages\":[]}".getBytes());

        MvcResult asyncResult = mockMvc.perform(multipart("/api/convert").file(file))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(asyncResult)).andExpect(status().isOk());

        verify(statsPublisher, org.mockito.Mockito.never()).publish(any());
    }

    @Test
    @DisplayName("POST /api/convert с пустым taskId='   ' — publish не вызывается")
    void noPublishWhenBlankTaskId() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json",
                "{\"messages\":[]}".getBytes());

        MvcResult asyncResult = mockMvc.perform(multipart("/api/convert")
                        .file(file)
                        .param("taskId", "   "))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(asyncResult)).andExpect(status().isOk());

        verify(statsPublisher, org.mockito.Mockito.never()).publish(any());
    }

    @Test
    @DisplayName("publisher.publish бросает exception при bytes_measured → ошибка проглатывается, response 200")
    void publisherExceptionOnBytesMeasuredSwallowed() throws Exception {
        doThrow(new RuntimeException("Redis down"))
                .when(statsPublisher).publish(any(StatsEventPayload.class));

        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json",
                "{\"messages\":[]}".getBytes());

        MvcResult asyncResult = mockMvc.perform(multipart("/api/convert")
                        .file(file)
                        .param("taskId", "task-pub-fail")
                        .param("botUserId", "42"))
                .andExpect(request().asyncStarted())
                .andReturn();

        // Streaming должен завершиться успешно, даже если publish упал
        mockMvc.perform(asyncDispatch(asyncResult)).andExpect(status().isOk());

        // publish был хотя бы раз вызван (bytes_measured) перед exception
        verify(statsPublisher, atLeastOnce()).publish(any(StatsEventPayload.class));
    }

    @Test
    @DisplayName("POST /api/convert при ошибке стриминга возвращает ответ без sentinel")
    void streamingFailureLeavesOutcomeToWorker() throws Exception {
        org.mockito.Mockito.doReturn(0).doThrow(new RuntimeException("simulated streaming failure"))
                .when(mockExporter).processStream(any(), any(), any(), org.mockito.ArgumentMatchers.eq(false));

        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json",
                "{\"messages\":[]}".getBytes());

        MvcResult asyncResult = mockMvc.perform(multipart("/api/convert")
                        .file(file)
                        .param("taskId", "task-fail")
                        .param("botUserId", "42"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult dispatched = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isInternalServerError())
                .andReturn();

        assertThat(dispatched.getResponse().getContentAsString()).doesNotEndWith("\n##OK##");
        verifyNoInteractions(statsPublisher);
    }
}
