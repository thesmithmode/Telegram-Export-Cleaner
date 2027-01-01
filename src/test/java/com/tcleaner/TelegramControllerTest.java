package com.tcleaner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.api.ApiExceptionHandler;
import com.tcleaner.api.TelegramController;
import com.tcleaner.core.MessageProcessor;
import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.events.StatsStreamPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TelegramControllerTest {
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TelegramController(
            new TelegramExporter(new ObjectMapper(), new MessageProcessor()),
            new StaticListableBeanFactory().getBeanProvider(StatsStreamPublisher.class),
            new SimpleMeterRegistry())).setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void workerLinkModePassesThroughTheConversionEndpoint() throws Exception {
        String json = """
                {"messages":[{"date":"2026-04-04T10:00:00","text":"read the guide",
                  "rendered_text":"read the [guide](https://example.com/hidden)"}]}
                """;
        MockMultipartFile file = new MockMultipartFile("file", "test.json", "application/json", json.getBytes(StandardCharsets.UTF_8));
        var result = mockMvc.perform(multipart("/api/convert").file(file).param("taskId", "worker").param("preserveLinks", "true"))
                .andExpect(request().asyncStarted()).andReturn();
        String output = "20260404 read the [guide](https://example.com/hidden)\n\n##OK##";
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(header().longValue("Content-Length", output.getBytes(StandardCharsets.UTF_8).length))
                .andExpect(content().string(output));
    }

    @Test
    void successfulStreamingCountsUtf8Bytes() throws Exception {
        String json = "{\"messages\":[{\"date\":\"2026-04-04T10:00:00\",\"text\":\"Привет\"}]}";
        MockMultipartFile file = new MockMultipartFile("file", "test.json", "application/json", json.getBytes(StandardCharsets.UTF_8));
        var result = mockMvc.perform(multipart("/api/convert").file(file))
                .andExpect(request().asyncStarted()).andReturn();
        String output = "20260404 Привет\n";
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(header().longValue("Content-Length", output.getBytes(StandardCharsets.UTF_8).length))
                .andExpect(content().string(output));
    }

    @Test
    void emptyFileReturnsBadRequest() throws Exception {
        mockMvc.perform(multipart("/api/convert").file(new MockMultipartFile("file", new byte[0])))
                .andExpect(status().isBadRequest());
    }

    @Test
    void healthReturnsUp() throws Exception {
        mockMvc.perform(get("/api/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }
}
