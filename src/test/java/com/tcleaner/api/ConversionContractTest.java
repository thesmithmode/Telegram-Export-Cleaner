package com.tcleaner.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.bot.BotExportStatusNotifier;
import com.tcleaner.core.MessageProcessor;
import com.tcleaner.core.TelegramExporter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import org.springframework.beans.factory.support.StaticListableBeanFactory;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConversionContractTest {
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new TelegramController(new TelegramExporter(new ObjectMapper(), new MessageProcessor()),
                    new StaticListableBeanFactory().getBeanProvider(com.tcleaner.dashboard.events.StatsStreamPublisher.class), new SimpleMeterRegistry()),
            new WorkerBotController(new StaticListableBeanFactory().getBeanProvider(BotExportStatusNotifier.class)))
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "{\"messages\":false}", "{\"messages\":[]} junk",
            "{\"messages\":[]}{}", "{\"messages\":[{\"date\":\"2026-02-01T10:00:00\",\"text\":\"partial\"},"})
    void rejectsMalformedInputBeforeStartingTheResponse(String json) throws Exception {
        mvc.perform(multipart("/api/convert").file("file", json.getBytes()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void emptyPublicExportHasNoWorkerTrailer() throws Exception {
        var request = mvc.perform(multipart("/api/convert")
                .file(new MockMultipartFile("file", "{\"messages\":[]}".getBytes()))).andReturn();
        mvc.perform(asyncDispatch(request)).andExpect(status().isOk()).andExpect(content().string(""));
    }

    @Test
    void missingFileIsAValidationError() throws Exception {
        mvc.perform(multipart("/api/convert")).andExpect(status().isBadRequest());
    }

    @Test
    void missingNotifierPreservesServiceUnavailable() throws Exception {
        mvc.perform(post("/api/worker/queue-position").param("taskId", "export_1").param("userId", "123")
                .param("chatId", "123").param("messageId", "45").param("position", "0").param("total", "1"))
                .andExpect(status().isServiceUnavailable());
    }
}
