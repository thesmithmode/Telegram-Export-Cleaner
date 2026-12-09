package com.tcleaner.dashboard.web;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.auth.telegram.MiniAppSettingsAuth;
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
import static org.mockito.Mockito.when;

@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("MiniAppController")
class MiniAppControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TelegramExporter mockExporter;

    @MockitoBean
    private MiniAppSettingsAuth miniAppSettingsAuth;

    @Test
    @DisplayName("GET /dashboard/mini-app — 200, доступно без аутентификации")
    void miniAppPageLoads() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app"))
                .andExpect(status().isOk())
                .andExpect(view().name("mini-app"))
                .andExpect(content().string(containsString("telegram-web-app.js")));
    }

    @Test
    @DisplayName("GET /dashboard/mini-app/ai-settings → публичный Mini App настроек ключей")
    void aiSettingsMiniAppLoadsForNormalTelegramUsers() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app/ai-settings"))
                .andExpect(status().isOk())
                .andExpect(view().name("mini-app-ai-settings"))
                .andExpect(content().string(containsString("Настройки ИИ")));
    }

    @Test
    @DisplayName("Mini App AI API uses its owner token, not admin session")
    void aiSettingsApiUsesMiniAppToken() throws Exception {
        when(miniAppSettingsAuth.owner("invalid-token")).thenThrow(new MiniAppSettingsAuth.Unauthorized());
        mockMvc.perform(get("/dashboard/mini-app/api/ai/settings")
                        .header("X-Mini-App-Session", "invalid-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Mini App AI API rejects a missing session header as unauthorized")
    void aiSettingsApiRejectsMissingSessionHeader() throws Exception {
        when(miniAppSettingsAuth.owner(null)).thenThrow(new MiniAppSettingsAuth.Unauthorized());
        mockMvc.perform(get("/dashboard/mini-app/api/ai/settings"))
                .andExpect(status().isUnauthorized());
    }
}
