package com.tcleaner.dashboard.config;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardDatabase;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;

import java.time.Instant;


/**
 * Матрица доступа администратора и блокировки старых USER-сессий.
 */
@DashboardHttpTest
@DisplayName("DashboardAccessIsolation")
class DashboardAccessIsolationIntegrationTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired private BotUserRepository botUserRepo;
    @Autowired private ChatRepository chatRepo;
    @Autowired private ExportEventRepository eventRepo;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired private CacheManager cacheManager;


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
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());
    }

    // ─── Публичный login ─────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /dashboard/login: login shell for anon/USER, overview for ADMIN")
    void loginPage() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange().expectStatus().isOk();
        http.as(USER_42).get().uri("/dashboard/login").exchange()
                .expectStatus().isOk();
        http.as(ADMIN).get().uri("/dashboard/login").exchange()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/overview", url));
    }

    @Test
    @DisplayName("GET /dashboard: anon→/login, USER=403, ADMIN→/overview")
    void rootRouting() throws Exception {
        http.anonymous().get().uri("/dashboard").exchange()
                .expectHeader().value("Location", actual -> http.assertLocation("/dashboard/login", actual));
        http.as(USER_42).get().uri("/dashboard").exchange()
                .expectStatus().isForbidden();
        http.as(ADMIN).get().uri("/dashboard").exchange()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/overview", url));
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
            http.as(USER_42).get().uri(url).exchange()
                    .expectStatus().isForbidden();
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
            http.as(ADMIN).get().uri(url).exchange()
                    .expectStatus().isOk();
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
            http.anonymous().get().uri(url).exchange()
                    .expectStatus().is3xxRedirection()
                    .expectHeader().value("Location", actual -> http.assertLocation("/dashboard/login", actual));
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
            http.as(USER_42).get().uri(url).exchange()
                    .expectStatus().isForbidden();
        }
    }

    @Test
    @DisplayName("USER IDOR-попытка → 403 (чужой botUserId в stats/user/{id})")
    void userCannotReachOtherUserStats() throws Exception {
        http.as(USER_42).get().uri("/dashboard/api/stats/user/99").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    void oldUserSessionsCannotAccessPersonalRoutes() throws Exception {
        for (String url : new String[]{"/dashboard/me", "/dashboard/about", "/dashboard/subscriptions",
                "/dashboard/api/me", "/dashboard/api/me/overview?userId=99", "/dashboard/api/me/events",
                "/dashboard/api/stats/overview", "/dashboard/api/stats/recent", "/dashboard/api/stats/user/42"}) {
            http.as(USER_42).get().uri(url).exchange().expectStatus().isForbidden();
        }
    }

    @Test
    void adminCanOpenMePage() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/me").exchange().expectStatus().isOk();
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
            http.as(ADMIN).get().uri(url).exchange()
                    .expectStatus().isOk()
                    .expectHeader().value("Cache-Control", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("no-store")));
        }
    }

    @Test
    @DisplayName("login-страница тоже no-store (mini-app entry не должен кэшироваться)")
    void loginPageIsNoStore() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectStatus().isOk()
                .expectHeader().value("Cache-Control", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    void roleAndReadableCookieCannotReplaceVerifiedTelegramOwnership() throws Exception {
        var legacy = new DashboardUserDetails("admin", "", ADMIN.getAuthorities(),
                com.tcleaner.dashboard.domain.DashboardRole.ADMIN, null);
        for (String path : new String[]{"/dashboard/overview", "/dashboard/api/stats/users",
                "/dashboard/api/stats/recent", "/dashboard/api/subscriptions"}) {
            http.as(legacy, "tg_uid=999").get().uri(path).exchange()
                    .expectStatus().isForbidden();
            http.as(org.springframework.security.core.userdetails.User.withUsername("admin").password("unused").roles("ADMIN").build()).get()
                    .uri(path).exchange()
                    .expectStatus().isForbidden();
        }
    }

    @Test
    void dashboardEventsDoNotExposeArbitraryLegacyWorkerDiagnostics() throws Exception {
        org.assertj.core.api.Assertions.assertThat(jdbc.update("UPDATE export_events SET status='FAILED', error_message=? WHERE task_id='a1'",
                "private-diagnostic-test-only")).isEqualTo(1);
        var result = http.as(ADMIN).get().uri("/dashboard/api/stats/recent").exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        org.assertj.core.api.Assertions.assertThat(result).contains("a1", "FAILED")
                .doesNotContain("private-diagnostic-test-only");
    }
}
