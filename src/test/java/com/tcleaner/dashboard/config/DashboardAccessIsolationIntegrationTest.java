package com.tcleaner.dashboard.config;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ExportEvent;
import com.tcleaner.dashboard.domain.ExportSource;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Матрица доступа администратора и блокировки старых USER-сессий.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
@DisplayName("DashboardAccessIsolation")
class DashboardAccessIsolationIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private BotUserRepository botUserRepo;
    @Autowired private ChatRepository chatRepo;
    @Autowired private ExportEventRepository eventRepo;
    @Autowired private EntityManager em;
    @Autowired private CacheManager cacheManager;

    @MockitoBean private TelegramExporter mockExporter;

    private static final DashboardUserDetails USER_42 = DashboardTestUsers.user("alice", 42L);
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();

    @BeforeEach
    void seed() {
        botUserRepo.save(BotUser.builder()
                .botUserId(42L).username("alice").displayName("Alice")
                .firstSeen(Instant.parse("2026-01-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z"))
                .totalExports(1).totalMessages(100L).totalBytes(1000L).build());
        botUserRepo.save(BotUser.builder()
                .botUserId(99L).username("mallory").displayName("Mallory")
                .firstSeen(Instant.parse("2026-02-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T15:00:00Z"))
                .totalExports(9).totalMessages(9000L).totalBytes(90000L).build());

        Chat chat = chatRepo.save(Chat.builder()
                .canonicalChatId("-100c").chatIdRaw("@c").chatTitle("C")
                .firstSeen(Instant.parse("2026-04-10T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z")).build());

        eventRepo.save(ExportEvent.builder()
                .taskId("a1").botUserId(42L).chatRefId(chat.getId())
                .startedAt(Instant.parse("2026-04-12T12:00:00Z"))
                .status(ExportStatus.COMPLETED).messagesCount(100L).bytesCount(1000L)
                .source(ExportSource.BOT)
                .createdAt(Instant.parse("2026-04-12T12:00:00Z"))
                .updatedAt(Instant.parse("2026-04-12T12:00:00Z")).build());
        eventRepo.save(ExportEvent.builder()
                .taskId("m1").botUserId(99L).chatRefId(chat.getId())
                .startedAt(Instant.parse("2026-04-14T12:00:00Z"))
                .status(ExportStatus.COMPLETED).messagesCount(9000L).bytesCount(90000L)
                .source(ExportSource.BOT)
                .createdAt(Instant.parse("2026-04-14T12:00:00Z"))
                .updatedAt(Instant.parse("2026-04-14T12:00:00Z")).build());
        em.flush();
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());
    }

    // ─── Публичный login ─────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /dashboard/login: login shell for anon/USER, overview for ADMIN")
    void loginPage() throws Exception {
        mockMvc.perform(get("/dashboard/login")).andExpect(status().isOk());
        mockMvc.perform(get("/dashboard/login").with(user(USER_42)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/dashboard/login").with(user(ADMIN)))
                .andExpect(redirectedUrl("/dashboard/overview"));
    }

    @Test
    @DisplayName("GET /dashboard: anon→/login, USER=403, ADMIN→/overview")
    void rootRouting() throws Exception {
        mockMvc.perform(get("/dashboard"))
                .andExpect(redirectedUrl("/dashboard/login"));
        mockMvc.perform(get("/dashboard").with(user(USER_42)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/dashboard").with(user(ADMIN)))
                .andExpect(redirectedUrl("/dashboard/overview"));
    }

    // ─── Admin-страницы: USER тихо улетает на /me ────────────────────────────

    @Test
    @DisplayName("USER не видит admin-страницы")
    void userCannotReachAdminPages() throws Exception {
        for (String url : new String[]{
                "/dashboard/overview",
                "/dashboard/users",
                "/dashboard/user/42",
                "/dashboard/user/99",
                "/dashboard/chats",
                "/dashboard/events"}) {
            mockMvc.perform(get(url).with(user(USER_42)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("ADMIN на admin-страницах → 200")
    void adminReachesAdminPages() throws Exception {
        for (String url : new String[]{
                "/dashboard/overview",
                "/dashboard/users",
                "/dashboard/user/42",
                "/dashboard/chats",
                "/dashboard/events"}) {
            mockMvc.perform(get(url).with(user(ADMIN)))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("Анонимный → 302 на /login для любого защищённого URL")
    void anonymousRedirectsToLogin() throws Exception {
        for (String url : new String[]{
                "/dashboard/overview",
                "/dashboard/users",
                "/dashboard/me",
                "/dashboard/api/stats/overview",
                "/dashboard/api/me/overview"}) {
            mockMvc.perform(get(url))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/dashboard/login"));
        }
    }

    // ─── Admin-API: USER не долетает ────────────────────────────────────────

    @Test
    @DisplayName("USER на admin-only API → 403 (ADMIN-exclusive endpoints)")
    void userForbiddenFromAdminOnlyApi() throws Exception {
        for (String url : new String[]{
                "/dashboard/api/stats/users",
                "/dashboard/api/stats/chats",
                "/dashboard/api/stats/timeseries",
                "/dashboard/api/stats/status-breakdown"}) {
            mockMvc.perform(get(url).with(user(USER_42)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("USER IDOR-попытка → 403 (чужой botUserId в stats/user/{id})")
    void userCannotReachOtherUserStats() throws Exception {
        mockMvc.perform(get("/dashboard/api/stats/user/99").with(user(USER_42)))
                .andExpect(status().isForbidden());
    }

    @Test
    void oldUserSessionsCannotAccessPersonalRoutes() throws Exception {
        for (String url : new String[]{"/dashboard/me", "/dashboard/about", "/dashboard/subscriptions",
                "/dashboard/api/me", "/dashboard/api/me/overview?userId=99", "/dashboard/api/me/events",
                "/dashboard/api/stats/overview", "/dashboard/api/stats/recent", "/dashboard/api/stats/user/42"}) {
            mockMvc.perform(get(url).with(user(USER_42))).andExpect(status().isForbidden());
        }
    }

    @Test
    void adminCanOpenMePage() throws Exception {
        mockMvc.perform(get("/dashboard/me").with(user(ADMIN))).andExpect(status().isOk());
    }

    // ─── Cache-Control: HTML дашборда не должен кэшироваться ────────────────
    // Корневой фикс бага переиспользования WebView в Telegram attachment menu —
    // no-store форсит сервер-рендер и не даёт браузеру отдать старый HTML
    // после смены identity.

    @Test
    @DisplayName("HTML дашборда отдаётся с Cache-Control: no-store (предотвращает кэш чужого identity)")
    void htmlPagesAreNoStore() throws Exception {
        for (String url : new String[]{
                "/dashboard/me",
                "/dashboard/overview",
                "/dashboard/users",
                "/dashboard/chats",
                "/dashboard/events"}) {
            mockMvc.perform(get(url).with(user(ADMIN)))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control",
                            org.hamcrest.Matchers.containsString("no-store")));
        }
    }

    @Test
    @DisplayName("login-страница тоже no-store (mini-app entry не должен кэшироваться)")
    void loginPageIsNoStore() throws Exception {
        mockMvc.perform(get("/dashboard/login"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control",
                        org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    void roleAndReadableCookieCannotReplaceVerifiedTelegramOwnership() throws Exception {
        var legacy = new DashboardUserDetails("admin", "", ADMIN.getAuthorities(),
                com.tcleaner.dashboard.domain.DashboardRole.ADMIN, null);
        for (String path : new String[]{"/dashboard/overview", "/dashboard/api/stats/users",
                "/dashboard/api/stats/recent", "/dashboard/api/subscriptions"}) {
            mockMvc.perform(get(path).with(user(legacy)).cookie(new jakarta.servlet.http.Cookie("tg_uid", "999")))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get(path).with(user("admin").roles("ADMIN")))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void dashboardEventsDoNotExposeArbitraryLegacyWorkerDiagnostics() throws Exception {
        em.createNativeQuery("UPDATE export_events SET status='FAILED', error_message=? WHERE task_id='a1'")
                .setParameter(1, "private-diagnostic-test-only").executeUpdate();
        var result = mockMvc.perform(get("/dashboard/api/stats/recent").with(user(ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(result).contains("a1", "FAILED")
                .doesNotContain("private-diagnostic-test-only");
    }
}
