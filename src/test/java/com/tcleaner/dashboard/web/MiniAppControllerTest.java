package com.tcleaner.dashboard.web;

import com.tcleaner.core.TelegramExporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("MiniAppController")
class MiniAppControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TelegramExporter mockExporter;

    @Test
    @DisplayName("GET /dashboard/mini-app — 200, доступно без аутентификации")
    void miniAppPageLoads() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app"))
                .andExpect(status().isOk())
                .andExpect(view().name("mini-app"))
                .andExpect(content().string(containsString("telegram-web-app.js")));
    }

    @Test
    @DisplayName("Retired AI Mini App routes return 404 without admin login")
    void retiredAiSettingsRoutesAreNotAvailable() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app/ai-settings"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/dashboard/mini-app/api/ai/settings"))
                .andExpect(status().isNotFound());
    }

    @Test
    @org.springframework.security.test.context.support.WithMockUser
    void retiredAiSettingsCannotBePostedEvenWhenSignedIn() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/dashboard/mini-app/api/ai/settings").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());
    }

}
