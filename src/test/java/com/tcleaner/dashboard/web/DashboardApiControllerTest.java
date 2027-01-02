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
 * RBAC-matrix интеграционные тесты {@code /dashboard/api/**}.
 */
@DashboardHttpTest
@DisplayName("DashboardApiController")
class DashboardApiControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired private BotUserRepository botUserRepo;
    @Autowired private ChatRepository chatRepo;
    @Autowired private ExportEventRepository eventRepo;
    @Autowired private CacheManager cacheManager;


    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();
    private static final DashboardUserDetails USER_1 = DashboardTestUsers.user("alice", 1L);

    @BeforeEach
    void seed() {
        botUserRepo.save(BotUser.builder()
                .botUserId(1L).username("alice").displayName("Alice")
                .firstSeen(Instant.parse("2026-01-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z"))
                .totalExports(2).totalMessages(300L).totalBytes(3000L).build());
        botUserRepo.save(BotUser.builder()
                .botUserId(2L).username("bob").displayName("Bob")
                .firstSeen(Instant.parse("2026-02-01T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T15:00:00Z"))
                .totalExports(1).totalMessages(50L).totalBytes(500L).build());

        Chat chat = chatRepo.save(Chat.builder()
                .canonicalChatId("-100chat1").chatIdRaw("@chat1")
                .chatTitle("Test Chat")
                .firstSeen(Instant.parse("2026-04-10T00:00:00Z"))
                .lastSeen(Instant.parse("2026-04-14T12:00:00Z")).build());

        eventRepo.save(event("t1", 1L, chat.getId(),
                Instant.parse("2026-04-10T12:00:00Z"), ExportStatus.COMPLETED, 100L, 1000L));
        eventRepo.save(event("t2", 1L, chat.getId(),
                Instant.parse("2026-04-12T12:00:00Z"), ExportStatus.COMPLETED, 200L, 2000L));
        eventRepo.save(event("t3", 2L, chat.getId(),
                Instant.parse("2026-04-14T12:00:00Z"), ExportStatus.FAILED, 50L, 500L));
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());
    }

    // ─── /me ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("/me для ADMIN: role=ADMIN, botUserId=null")
    void meAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/me").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.username").isEqualTo("admin")
                .jsonPath("$.role").isEqualTo("ADMIN")
                .jsonPath("$.botUserId").hasJsonPath()
                .jsonPath("$.botUserId").doesNotExist();
    }

    @Test
    @DisplayName("/me для USER: role=USER, botUserId=1")
    void meUser() throws Exception {
        http.controllers().as(USER_1).get().uri("/dashboard/api/me").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.role").isEqualTo("USER")
                .jsonPath("$.botUserId").isEqualTo(1);
    }

    // ─── /stats/overview ─────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /overview без userId — суммирует всех")
    void overviewAdminNoFilter() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/overview?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(3)
                .jsonPath("$.totalMessages").isEqualTo(350);
    }

    @Test
    @DisplayName("ADMIN: /overview?userId=2 — только bob")
    void overviewAdminFilteredByUser() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/overview?period={p0}&from={p1}&to={p2}&userId={p3}", "custom", "2026-04-08", "2026-04-15", "2")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(1);
    }

    @Test
    @DisplayName("USER: /overview — всегда своя статистика")
    void overviewUserOnlyOwn() throws Exception {
        http.controllers().as(USER_1).get()
                .uri("/dashboard/api/stats/overview?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.totalExports").isEqualTo(2);
    }

    @Test
    @DisplayName("USER: /overview?userId=2 — 403 (чужой id)")
    void overviewUserForbiddenOnOtherId() throws Exception {
        http.controllers().as(USER_1).get()
                .uri("/dashboard/api/stats/overview?period={p0}&from={p1}&to={p2}&userId={p3}", "custom", "2026-04-08", "2026-04-15", "2")
                .exchange()
                .expectStatus().isForbidden();
    }

    // ─── /stats/users (ADMIN-only) ───────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/users — список юзеров")
    void usersListAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSizeGreaterThanOrEqualTo(2));
    }


    @Test
    @DisplayName("ADMIN: /stats/users — пустой список возвращается как []")
    void usersListAdminEmpty() throws Exception {
        eventRepo.deleteAll();
        botUserRepo.deleteAll();
        cacheManager.getCacheNames().forEach(n -> cacheManager.getCache(n).clear());

        http.as(ADMIN).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(0));
    }

    @Test
    @DisplayName("USER: /stats/users — 403 (URL-guard в security config)")
    void usersListUserForbidden() throws Exception {
        http.as(USER_1).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isForbidden();
    }

    // ─── /stats/user/{botUserId} ─────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/user/1 — деталь alice")
    void userDetailAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/user/1").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.username").isEqualTo("alice");
    }

    @Test
    @DisplayName("USER_1: /stats/user/1 — свои данные, 200")
    void userDetailUserOwn() throws Exception {
        http.controllers().as(USER_1).get().uri("/dashboard/api/stats/user/1").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.username").isEqualTo("alice");
    }

    @Test
    @DisplayName("USER_1: /stats/user/2 — чужие данные, 403")
    void userDetailUserForbidden() throws Exception {
        http.controllers().as(USER_1).get().uri("/dashboard/api/stats/user/2").exchange()
                .expectStatus().isForbidden();
    }

    // ─── /stats/chats ────────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/chats — три экспорта в чате")
    void chatsAdmin() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/chats?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$[0].exportCount").isEqualTo(3);
    }

    // ─── /stats/timeseries ───────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/timeseries?metric=exports — все 8 дней (пустые = 0)")
    void timeSeriesAdmin() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&metric={p3}", "custom", "2026-04-08", "2026-04-15", "exports")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(8));
    }

    @Test
    @DisplayName("/stats/timeseries?granularity=bogus — 400")
    void timeSeriesBadGranularity() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "bogus")
                .exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("/stats/timeseries?granularity=day — 200, явное day grouping")
    void timeSeriesGranularityDay() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "day")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/timeseries?granularity=week — 200, week grouping")
    void timeSeriesGranularityWeek() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "week")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/timeseries?granularity=month — 200, month grouping")
    void timeSeriesGranularityMonth() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "month")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/timeseries?granularity=auto — 200, дефолтная (base granularity сохранена)")
    void timeSeriesGranularityAuto() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "auto")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/timeseries?granularity= (пустая строка) — 200, ранний выход из overrideGranularity")
    void timeSeriesGranularityBlank() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}&to={p2}&granularity={p3}", "custom", "2026-04-08", "2026-04-15", "  ")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/users?period=all → topUsers (без period filter)")
    void usersAllBranch() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/users?period={p0}", "all").exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("/stats/users без period → topUsers (period==null branch)")
    void usersNoPeriodBranch() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isOk();
    }

    // ─── /stats/status-breakdown ─────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/status-breakdown — COMPLETED=2, FAILED=1")
    void statusBreakdownAdmin() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/status-breakdown?period={p0}&from={p1}&to={p2}", "custom", "2026-04-08", "2026-04-15")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.COMPLETED").isEqualTo(2)
                .jsonPath("$.FAILED").isEqualTo(1);
    }

    // ─── /stats/recent ───────────────────────────────────────────────────────

    @Test
    @DisplayName("ADMIN: /stats/recent — 3 записи DESC по started_at")
    void eventsAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/recent").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(3))
                .jsonPath("$[0].taskId").isEqualTo("t3");
    }

    @Test
    @DisplayName("USER_1: /stats/recent — только свои 2 записи")
    void eventsUserOnlyOwn() throws Exception {
        http.controllers().as(USER_1).get().uri("/dashboard/api/stats/recent").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(2));
    }

    @Test
    @DisplayName("USER_1: /stats/recent?userId=2 — 403")
    void eventsUserForbidden() throws Exception {
        http.controllers().as(USER_1).get().uri("/dashboard/api/stats/recent?userId={p0}", "2").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("ADMIN: /stats/recent?status=FAILED — только 1 запись")
    void eventsFilterByStatus() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/api/stats/recent?status={p0}", "FAILED").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$").value(items -> org.assertj.core.api.Assertions.assertThat((java.util.List<?>) items).hasSize(1))
                .jsonPath("$[0].status").isEqualTo("FAILED");
    }

    // ─── Bad params ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("/stats/timeseries?from=bad-date → 400")
    void badDateParam() throws Exception {
        http.as(ADMIN).get()
                .uri("/dashboard/api/stats/timeseries?period={p0}&from={p1}", "custom", "not-a-date")
                .exchange()
                .expectStatus().isBadRequest();
    }

    private ExportEvent event(String taskId, long botUserId, long chatRefId,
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
