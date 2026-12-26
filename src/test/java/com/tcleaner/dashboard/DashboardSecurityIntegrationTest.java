package com.tcleaner.dashboard;

import com.tcleaner.core.TelegramExporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Интеграционные тесты безопасности: два SecurityFilterChain работают независимо.
 * Dashboard-цепочка требует аутентификацию; API-цепочка остаётся STATELESS.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("Dashboard Security Integration")
class DashboardSecurityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TelegramExporter mockExporter;

    // ─── Dashboard chain: неаутентифицированный доступ ───────────────────────

    @Test
    @DisplayName("GET /dashboard/overview без аутентификации → 302 redirect на login")
    void unauthenticatedDashboardRedirectsToLogin() throws Exception {
        mockMvc.perform(get("/dashboard/overview"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/dashboard/login"));
    }

    @Test
    @DisplayName("GET /dashboard/login без аутентификации → не 401/403 (permitAll)")
    void loginPageIsPermitted() throws Exception {
        int status = mockMvc.perform(get("/dashboard/login"))
                .andReturn().getResponse().getStatus();
        // Может быть 200 (если контроллер есть) или 404 (нет контроллера ещё).
        // Главное — не 401 и не 403.
        org.assertj.core.api.Assertions.assertThat(status)
                .isNotIn(401, 403);
    }

    // ─── Dashboard RBAC ───────────────────────────────────────────────────────

    @Test
    @DisplayName("USER не может открыть /dashboard/api/stats/users → 403")
    @WithMockUser(username = "bob", roles = {"USER"})
    void userForbiddenFromUsersEndpoint() throws Exception {
        mockMvc.perform(get("/dashboard/api/stats/users"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Проверенный владелец видит /dashboard/api/stats/users")
    void adminCanAccessUsersEndpoint() throws Exception {
        mockMvc.perform(get("/dashboard/api/stats/users").with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                        .user(DashboardTestUsers.admin()))).andExpect(status().isOk());
    }

    @Test
    void exportAccountSnapshotIsOwnerOnlyEvenWhenTelemetryIsUnavailable() throws Exception {
        var endpoint = "/dashboard/api/admin/system-health";
        mockMvc.perform(get(endpoint)).andExpect(status().is3xxRedirection());
        mockMvc.perform(get(endpoint).with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                        .user(DashboardTestUsers.admin(1001L)))).andExpect(status().isForbidden());
        mockMvc.perform(get(endpoint).with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                        .user(DashboardTestUsers.admin())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").isBoolean())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    void previousOwnerLosesAccessEvenIfHisSessionStillHasAdminRole() throws Exception {
        var old = DashboardTestUsers.admin(1001L);
        mockMvc.perform(get("/dashboard/api/stats/users").with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(old)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/dashboard/login").with(
                org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(old)))
                .andExpect(status().isOk());
    }

    // ─── API chain: прежнее поведение не сломано ─────────────────────────────

    @Test
    @DisplayName("GET /api/health → 200 (API chain работает)")
    void apiHealthStillAvailable() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("GET /api/health → без JSESSIONID (API chain STATELESS)")
    void apiIsStateless() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(cookie().doesNotExist("JSESSIONID"));
    }

    @Test
    @DisplayName("GET /api/health → Content-Security-Policy сохранён")
    void apiCspPreserved() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("default-src 'none'")));
    }

    @Test
    @DisplayName("GET /dashboard/login/telegram без аутентификации → не 401/403 (permitAll)")
    void telegramCallbackIsPermitted() throws Exception {
        int status = mockMvc.perform(get("/dashboard/login/telegram")
                        .param("id", "1").param("auth_date", "1").param("hash", "bad"))
                .andReturn().getResponse().getStatus();
        org.assertj.core.api.Assertions.assertThat(status).isNotIn(401, 403);
    }

    @Test
    @DisplayName("dashboard CSP содержит разрешение для telegram.org")
    void dashboardCspContainsTelegramOrg() throws Exception {
        mockMvc.perform(get("/dashboard/login"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("https://telegram.org")))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("style-src 'self';")))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("'unsafe-inline'"))));
    }

    @Test
    @DisplayName("Mini App CSP содержит frame-ancestors для Telegram Web iframe")
    void miniAppCspAllowsTelegramFrameAncestors() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("frame-ancestors 'self' https://web.telegram.org")));
    }

    @Test
    @DisplayName("обычный dashboard CSP запрещает embedding")
    void dashboardCspDisallowsFrameAncestors() throws Exception {
        mockMvc.perform(get("/dashboard/login"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.containsString("frame-ancestors 'none'")))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("frame-ancestors 'self' https://web.telegram.org"))));
    }

    @Test
    @DisplayName("dashboard CSP не содержит устаревший frame-src oauth.telegram.org")
    void dashboardCspDoesNotContainLoginWidgetFrameSrc() throws Exception {
        mockMvc.perform(get("/dashboard/login"))
                .andExpect(header().string("Content-Security-Policy",
                        org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("oauth.telegram.org"))));
    }

    @Test
    @DisplayName("обычный dashboard отправляет X-Frame-Options DENY")
    void dashboardSendsDenyXFrameOptions() throws Exception {
        mockMvc.perform(get("/dashboard/login"))
                .andExpect(header().string("X-Frame-Options", "DENY"));
    }

    @Test
    @DisplayName("Mini App не отправляет X-Frame-Options (использует route-scoped frame-ancestors CSP)")
    void miniAppDoesNotSendXFrameOptions() throws Exception {
        mockMvc.perform(get("/dashboard/mini-app"))
                .andExpect(header().doesNotExist("X-Frame-Options"));
    }

    @Test
    @DisplayName("GET /dashboard/js/mini-app.js → 200 (статический ресурс раздаётся без аутентификации)")
    void miniAppJsIsPermitted() throws Exception {
        mockMvc.perform(get("/dashboard/js/mini-app.js"))
                .andExpect(status().isOk());
    }
}
