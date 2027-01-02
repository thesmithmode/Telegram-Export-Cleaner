package com.tcleaner.dashboard.web;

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
 * Тесты личного API {@code /dashboard/api/me/**}.
 * Ключевой инвариант: скоуп ВСЕГДА = {@code principal.botUserId}.
 * Любой {@code ?userId=...} в query-string контроллером не принимается и ни
 * на что не влияет — защита от IDOR.
 */
@DashboardHttpTest
@DisplayName("DashboardMeApiController")
class DashboardMeApiControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired private BotUserRepository botUserRepo;
    @Autowired private ChatRepository chatRepo;
    @Autowired private ExportEventRepository eventRepo;
    @Autowired private CacheManager cacheManager;


    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();
    private static final DashboardUserDetails USER_42 = DashboardTestUsers.user("alice", 42L);
    private static final DashboardUserDetails UNBOUND = DashboardTestUsers.unboundUser();

    @BeforeEach
    void seed() {
        botUserRepo.save(BotUser.builder()
                .botUserId(42L).username("alice").displayName("Alice")
                .firstSeen(Instant.parse("2026-01-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z"))
                .totalExports(2).totalMessages(300L).totalBytes(3000L).build());
        botUserRepo.save(BotUser.builder()
                .botUserId(999L).username("mallory").displayName("Mallory")
                .firstSeen(Instant.parse("2026-02-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T15:00:00Z"))
                .totalExports(5).totalMessages(5000L).totalBytes(50000L).build());

        Chat chat = chatRepo.save(Chat.builder()
                .canonicalChatId("-100chat1").chatIdRaw("@chat1")
                .chatTitle("Test Chat")
                .firstSeen(Instant.parse("2026-04-10T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z")).build());

        eventRepo.save(ev("t1", 42L, chat.getId(),
                Instant.parse("2026-04-10T12:00:00Z"), ExportStatus.COMPLETED, 100L, 1000L));
        eventRepo.save(ev("t2", 42L, chat.getId(),
                Instant.parse("2026-04-12T12:00:00Z"), ExportStatus.COMPLETED, 200L, 2000L));
        eventRepo.save(ev("m1", 999L, chat.getId(),
                Instant.parse("2026-04-14T12:00:00Z"), ExportStatus.COMPLETED, 5000L, 50000L));
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());
    }

    // ─── /overview ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("USER botUserId=42 → /overview возвращает только свои счётчики")
    void overviewScopedToPrincipal() throws Exception {
        http.controllers().as(USER_42).get()
                .uri("/dashboard/api/me/overview?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(2)
                .jsonPath("$.totalMessages").isEqualTo(300);
    }

    @Test
    @DisplayName("IDOR: USER botUserId=42 + ?userId=999 — параметр игнорируется, отвечаем по 42")
    void overviewIgnoresUserIdParam() throws Exception {
        http.controllers().as(USER_42).get()
                .uri("/dashboard/api/me/overview?period={p0}&from={p1}&to={p2}&userId={p3}", "custom", "2026-04-08", "2026-04-15", "999")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(2)
                .jsonPath("$.totalMessages").isEqualTo(300);
    }

    @Test
    @DisplayName("USER без botUserId → пустой OverviewDto, HTTP 200")
    void overviewEmptyForUnboundUser() throws Exception {
        http.controllers().as(UNBOUND).get().uri("/dashboard/api/me/overview").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(0)
                .jsonPath("$.totalMessages").isEqualTo(0)
                .jsonPath("$.totalBytes").isEqualTo(0);
    }

    @Test
    @DisplayName("ADMIN без bot-привязки → пустой DTO (ADMIN пользуется /api/stats/*)")
    void overviewAdminWithoutBotUserId() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/me/overview").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(0);
    }

    @Test
    @DisplayName("Анонимный → 302 на /dashboard/login")
    void overviewAnonymous() throws Exception {
        http.anonymous().get().uri("/dashboard/api/me/overview").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    // ─── /chats ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("USER → /chats возвращает чаты только по своему botUserId")
    void chatsScoped() throws Exception {
        http.controllers().as(USER_42).get()
                .uri("/dashboard/api/me/chats?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$[0].exportCount").isEqualTo(2);
    }

    @Test
    @DisplayName("USER botUserId=null → /chats отдаёт []")
    void chatsEmptyForUnbound() throws Exception {
        http.controllers().as(UNBOUND).get().uri("/dashboard/api/me/chats").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").isArray()
                .jsonPath("$").isEmpty();
    }

    // ─── /events ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("USER → /events только свои 2 записи, не видит события чужого botUserId")
    void eventsScoped() throws Exception {
        http.controllers().as(USER_42).get().uri("/dashboard/api/me/events").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(2));
    }

    @Test
    @DisplayName("USER botUserId=null → /events отдаёт []")
    void eventsEmptyForUnbound() throws Exception {
        http.controllers().as(UNBOUND).get().uri("/dashboard/api/me/events").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").isArray()
                .jsonPath("$").isEmpty();
    }

    // ─── /timeseries ────────────────────────────────────────────────────────

    @Test
    @DisplayName("USER → /timeseries только свои точки, пустые дни = 0")
    void timeseriesScoped() throws Exception {
        http.controllers().as(USER_42).get()
                .uri("/dashboard/api/me/timeseries?period={p0}&from={p1}&to={p2}&metric={p3}", "custom", "2026-04-08", "2026-04-15", "exports")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(8));
    }

    // ─── /status-breakdown ──────────────────────────────────────────────────

    @Test
    @DisplayName("USER → /status-breakdown только по своим событиям")
    void statusBreakdownScoped() throws Exception {
        http.controllers().as(USER_42).get()
                .uri("/dashboard/api/me/status-breakdown?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.COMPLETED").isEqualTo(2);
    }

    private ExportEvent ev(String taskId, long botUserId, long chatRefId,
                           Instant startedAt, ExportStatus status,
                           Long messages, Long bytes) {
        return ExportEvent.builder()
                .taskId(taskId).botUserId(botUserId).chatRefId(chatRefId)
                .startedAt(startedAt).status(status)
                .messagesCount(messages).bytesCount(bytes)
                .source(ExportSource.BOT)
                .createdAt(startedAt).updatedAt(startedAt)
                .build();
    }
}
