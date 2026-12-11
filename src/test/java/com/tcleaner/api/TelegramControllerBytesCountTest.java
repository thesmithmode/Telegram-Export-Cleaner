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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Проверяет, что TelegramController публикует bytes_measured
 * в Stats-стрим после успешной стриминг-конвертации.
 * StreamingResponseBody выполняется асинхронно — используем asyncDispatch.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("TelegramController — bytes counting & stats publish")
class TelegramControllerBytesCountTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TelegramExporter mockExporter;

    @MockitoBean
    private StatsStreamPublisher statsPublisher;

    @Autowired
    private ExportEventIngestionService ingestion;

    @Autowired
    private ExportEventRepository events;

    @Autowired
    private BotUserRepository users;

    @Autowired
    private StatsQueryService stats;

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

        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json", "{\"messages\":[]}".getBytes());
        MvcResult conversion = mockMvc.perform(multipart("/api/convert")
                        .file(file).param("taskId", task)
                        .param("botUserId", String.valueOf(userId)).param("messagesCount", "100"))
                .andExpect(request().asyncStarted()).andReturn();
        mockMvc.perform(asyncDispatch(conversion)).andExpect(status().isOk());

        ArgumentCaptor<StatsEventPayload> captor = ArgumentCaptor.forClass(StatsEventPayload.class);
        verify(statsPublisher, atLeastOnce()).publish(captor.capture());
        var conversionEvents = captor.getAllValues();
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
        // T23: Python java_client проверяет endswith("\n##OK##") как единственный
        // надёжный признак целостности. HTTP 200 + headers уходят ДО записи body,
        // status_code=200 не гарантирует non-truncated content.
        MockMultipartFile file = new MockMultipartFile(
                "file", "result.json", "application/json",
                "{\"messages\":[]}".getBytes());

        MvcResult asyncResult = mockMvc.perform(multipart("/api/convert")
                        .file(file)
                        .param("taskId", "sentinel-test"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult dispatched = mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();

        String body = dispatched.getResponse().getContentAsString();
        assertThat(body)
                .as("успешный response должен заканчиваться sentinel — иначе Python считает truncated")
                .endsWith("\n##OK##");
    }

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
