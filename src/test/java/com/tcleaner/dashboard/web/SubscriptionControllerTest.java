package com.tcleaner.dashboard.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.dto.CreateSubscriptionRequest;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.ScheduleAllowance;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc-тесты RBAC-матрицы {@code /dashboard/api/subscriptions/**}.
 * Реальный доступ проверяется через {@code user(...)}, область видимости данных
 * внутри контроллера — через {@link DashboardTestUsers#controllerPrincipal}.
 * {@link SubscriptionService} подменяется {@code @MockitoBean}: поведение задаётся per-test.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("SubscriptionController")
class SubscriptionControllerTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @MockitoBean private SubscriptionService subscriptionService;
    @MockitoBean private ChatUpserter chatUpserter;
    @MockitoBean private ChatRepository chatRepository;
    @MockitoBean private ChatSubscriptionRepository subscriptionRepository;
    @MockitoBean private BotUserRepository botUserRepository;
    @MockitoBean private TelegramExporter mockExporter;

    private static final DashboardUserDetails ADMIN   = DashboardTestUsers.admin();
    private static final DashboardUserDetails USER_1  = DashboardTestUsers.user("alice", 1L);
    private static final DashboardUserDetails USER_2  = DashboardTestUsers.user("bob",   2L);
    private static final DashboardUserDetails UNBOUND = DashboardTestUsers.unboundUser();

    private static ChatSubscription archivedSubscription() {
        var sub = stubSubscription(42, 1);
        sub.setStatus(SubscriptionStatus.ARCHIVED);
        sub.setVersion(9007199254740993L);
        return sub;
    }

    @Test
    void archiveRequiresVerifiedDashboardOwner() throws Exception {
        mockMvc.perform(get("/dashboard/api/subscriptions").with(user(USER_1))
                        .param("page", "0").param("status", "ARCHIVED"))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch("/dashboard/api/subscriptions/42/restore").with(user(USER_1)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"7\"}"))
                .andExpect(status().isForbidden());
        verify(subscriptionRepository, never()).findAllByBotUserIdAndStatus(anyLong(), any(), any(Pageable.class));
        verify(subscriptionService, never()).restore(anyLong(), anyLong(), anyLong());
    }

    @Test
    void dashboardOwnerListsAndRestoresArchivedRevision() throws Exception {
        var archived = archivedSubscription();
        when(subscriptionRepository.findAllByStatus(eq(SubscriptionStatus.ARCHIVED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(archived)));
        when(subscriptionRepository.countByStatus(SubscriptionStatus.ARCHIVED)).thenReturn(1L);
        mockMvc.perform(get("/dashboard/api/subscriptions").with(user(ADMIN))
                        .param("page", "0").param("status", "ARCHIVED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.ALL").value(1))
                .andExpect(jsonPath("$.content[0].status").value("ARCHIVED"))
                .andExpect(jsonPath("$.content[0].version").value("9007199254740993"));
        when(subscriptionService.findById(42L)).thenReturn(Optional.of(archived));
        when(subscriptionService.restore(42L, 1L, 9007199254740993L)).thenReturn(stubSubscription(42, 1));
        mockMvc.perform(patch("/dashboard/api/subscriptions/42/restore").with(user(ADMIN)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"9007199254740993\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void filtersBeforePaginationAndScopesCountsToUser() throws Exception {
        when(subscriptionRepository.findAllByBotUserIdAndStatus(eq(1L), eq(SubscriptionStatus.ARCHIVED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(archivedSubscription())));
        when(subscriptionRepository.countByBotUserIdAndStatus(1L, SubscriptionStatus.ACTIVE)).thenReturn(2L);
        when(subscriptionRepository.countByBotUserIdAndStatus(1L, SubscriptionStatus.PAUSED)).thenReturn(3L);
        when(subscriptionRepository.countByBotUserIdAndStatus(1L, SubscriptionStatus.ARCHIVED)).thenReturn(4L);
        mockMvc.perform(get("/dashboard/api/subscriptions").with(DashboardTestUsers.controllerPrincipal(USER_1))
                        .param("page", "0").param("status", "ARCHIVED").param("userId", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counts.ALL").value(9))
                .andExpect(jsonPath("$.counts.ARCHIVED").value(4));
        verify(subscriptionRepository).findAllByBotUserIdAndStatus(eq(1L), eq(SubscriptionStatus.ARCHIVED), any(Pageable.class));
    }

    @Test
    void restoreUsesExactVersionAndRejectsOtherOwner() throws Exception {
        var sub = archivedSubscription();
        when(subscriptionService.findById(42L)).thenReturn(Optional.of(sub));
        when(subscriptionService.restore(42L, 1L, 9007199254740993L)).thenReturn(stubSubscription(42, 1));
        mockMvc.perform(patch("/dashboard/api/subscriptions/42/restore").with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"9007199254740993\"}"))
                .andExpect(status().isOk());
        verify(subscriptionService).restore(42L, 1L, 9007199254740993L);
        mockMvc.perform(patch("/dashboard/api/subscriptions/42/restore").with(DashboardTestUsers.controllerPrincipal(USER_2)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"1\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void staleRestoreReturnsConflict() throws Exception {
        when(subscriptionService.findById(42L)).thenReturn(Optional.of(archivedSubscription()));
        when(subscriptionService.restore(42L, 1L, 7L)).thenThrow(new IllegalStateException("stale"));
        mockMvc.perform(patch("/dashboard/api/subscriptions/42/restore").with(user(ADMIN)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":\"7\"}"))
                .andExpect(status().isConflict());
    }

    // ─── Вспомогательные фабрики ────────────────────────────────────────────

    private static ChatSubscription stubSubscription(long id, long botUserId) {
        Instant now = Instant.parse("2026-04-23T12:00:00Z");
        return ChatSubscription.builder()
                .id(id)
                .botUserId(botUserId)
                .chatRefId(100L)
                .periodHours(24)
                .desiredTimeMsk("09:00")
                .sinceDate(now.minusSeconds(3600))
                .status(SubscriptionStatus.ACTIVE)
                .consecutiveFailures(0)
                .lastRunAt(null)
                .lastSuccessAt(null)
                .lastFailureAt(null)
                .lastConfirmAt(now)
                .confirmSentAt(null)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private static Chat stubChat(long id) {
        return Chat.builder().id(id).chatIdRaw(String.valueOf(id)).build();
    }

    private static Chat stubChatWithTitle(long id, String title) {
        return Chat.builder().id(id).chatIdRaw(String.valueOf(id)).chatTitle(title).build();
    }

    private static BotUser stubBotUser(long botUserId, String username, String displayName) {
        Instant now = Instant.parse("2026-04-23T12:00:00Z");
        return BotUser.builder()
                .botUserId(botUserId).username(username).displayName(displayName)
                .firstSeen(now).lastSeen(now)
                .totalExports(0).totalMessages(0L).totalBytes(0L)
                .build();
    }

    // ─── LIST ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("list: USER видит только свои подписки — сервис вызван с principal.botUserId, параметр userId игнорируется")
    void listUser_seesOnlyOwn() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.listForUser(1L)).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChat(100L)));

        mockMvc.perform(get("/dashboard/api/subscriptions")
                        .param("userId", "999")   // должен игнорироваться
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$[0].botUserId").value(1))
                .andExpect(jsonPath("$[0].id").value(10));

        verify(subscriptionService).listForUser(1L);
    }

    @Test
    @DisplayName("list: ADMIN без userId — listAll(Pageable)")
    void listAdmin_noUserId_callsListAll() throws Exception {
        ChatSubscription sub1 = stubSubscription(10L, 1L);
        ChatSubscription sub2 = stubSubscription(20L, 2L);
        Page<ChatSubscription> page = new PageImpl<>(List.of(sub1, sub2));
        when(subscriptionService.listAll(any(Pageable.class))).thenReturn(page);
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChat(100L)));

        mockMvc.perform(get("/dashboard/api/subscriptions")
                        .with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        verify(subscriptionService).listAll(any(Pageable.class));
    }

    @Test
    @DisplayName("list: ADMIN с userId — listForUser(userId)")
    void listAdmin_withUserId_callsListForUser() throws Exception {
        ChatSubscription sub = stubSubscription(20L, 2L);
        when(subscriptionService.listForUser(2L)).thenReturn(List.of(sub));
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChat(100L)));

        mockMvc.perform(get("/dashboard/api/subscriptions")
                        .param("userId", "2")
                        .with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].botUserId").value(2));

        verify(subscriptionService).listForUser(2L);
    }

    // ─── GET by ID ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("get: USER пытается открыть чужую → 404 (anti-IDOR: не раскрывает существование)")
    void getById_user_foreignSubscription_404() throws Exception {
        ChatSubscription foreignSub = stubSubscription(20L, 2L);
        when(subscriptionService.findById(20L)).thenReturn(Optional.of(foreignSub));

        mockMvc.perform(get("/dashboard/api/subscriptions/20")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("get: подписка не найдена → 404")
    void getById_notFound_404() throws Exception {
        when(subscriptionService.findById(99L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/dashboard/api/subscriptions/99")
                        .with(user(ADMIN)))
                .andExpect(status().isNotFound());
    }

    // ─── CREATE ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("create: USER создаёт свою → 201 + SubscriptionDto, сервис вызван с principal.botUserId")
    void create_user_ownSubscription_201() throws Exception {
        Instant sinceDate = Instant.parse("2026-04-23T09:00:00Z");
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "@valid_chat", 24, "09:00", sinceDate);

        Chat chat = stubChat(100L);
        when(chatUpserter.upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any())).thenReturn(chat);
        when(chatRepository.findById(100L)).thenReturn(Optional.of(chat));

        ChatSubscription created = stubSubscription(10L, 1L);
        when(subscriptionService.create(eq(1L), eq(100L), eq(24), eq("09:00"), eq(sinceDate)))
                .thenReturn(created);

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.botUserId").value(1));

        verify(subscriptionService).create(1L, 100L, 24, "09:00", sinceDate);
    }

    @Test
    @DisplayName("create: ADMIN → 403 (AccessDeniedException)")
    void create_admin_403() throws Exception {
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "100", 24, "09:00", Instant.parse("2026-04-23T09:00:00Z"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(user(ADMIN)).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("create: лимит тарифа → 409")
    void create_scheduleLimit_409() throws Exception {
        Instant sinceDate = Instant.parse("2026-04-23T09:00:00Z");
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "@valid_chat", 24, "09:00", sinceDate);

        Chat chat = stubChat(100L);
        when(chatUpserter.upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any())).thenReturn(chat);
        when(subscriptionService.create(anyLong(), anyLong(), anyInt(), anyString(), any()))
                .thenThrow(new SubscriptionService.ScheduleLimitReached());

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULE_LIMIT"));
    }

    @Test
    void resumeAtLimitReturnsTheSameConflictCode() throws Exception {
        var sub = stubSubscription(10L, 1L);
        sub.setStatus(SubscriptionStatus.PAUSED);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        when(subscriptionService.resume(10L)).thenThrow(new SubscriptionService.ScheduleLimitReached());
        mockMvc.perform(patch("/dashboard/api/subscriptions/10/resume")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULE_LIMIT"));
    }

    @Test
    @DisplayName("create: IllegalArgumentException (невалидный period) → 400")
    void create_invalidPeriod_400() throws Exception {
        Instant sinceDate = Instant.parse("2026-04-23T09:00:00Z");
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "@valid_chat", 999, "09:00", sinceDate);

        Chat chat = stubChat(100L);
        when(chatUpserter.upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any())).thenReturn(chat);
        when(subscriptionService.create(anyLong(), anyLong(), anyInt(), anyString(), any()))
                .thenThrow(new IllegalArgumentException("period_hours must be 24/48/72/168"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isBadRequest());
    }

    // ─── PAUSE ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("pause: USER чужую → 404 (anti-IDOR: не раскрывает существование)")
    void pause_user_foreignSubscription_404() throws Exception {
        ChatSubscription foreignSub = stubSubscription(20L, 2L);
        when(subscriptionService.findById(20L)).thenReturn(Optional.of(foreignSub));

        mockMvc.perform(patch("/dashboard/api/subscriptions/20/pause")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("pause: USER свою → 200")
    void pause_user_ownSubscription_200() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));

        ChatSubscription paused = stubSubscription(10L, 1L);
        paused.setStatus(SubscriptionStatus.PAUSED);
        when(subscriptionService.pause(10L)).thenReturn(paused);
        when(chatRepository.findById(100L)).thenReturn(Optional.of(stubChat(100L)));

        mockMvc.perform(patch("/dashboard/api/subscriptions/10/pause")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));
    }

    @Test
    @DisplayName("pause: ADMIN может паузить чужую подписку → 200")
    void pause_admin_foreignSubscription_200() throws Exception {
        ChatSubscription foreignSub = stubSubscription(20L, 2L);
        when(subscriptionService.findById(20L)).thenReturn(Optional.of(foreignSub));

        ChatSubscription paused = stubSubscription(20L, 2L);
        paused.setStatus(SubscriptionStatus.PAUSED);
        when(subscriptionService.pause(20L)).thenReturn(paused);
        when(chatRepository.findById(100L)).thenReturn(Optional.of(stubChat(100L)));

        mockMvc.perform(patch("/dashboard/api/subscriptions/20/pause")
                        .with(user(ADMIN)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(20))
                .andExpect(jsonPath("$.status").value("PAUSED"));

        verify(subscriptionService).pause(20L);
    }

    // ─── RESUME ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("resume: USER свою → 200 + обновлённый SubscriptionDto")
    void resume_user_ownSubscription_200() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        sub.setStatus(SubscriptionStatus.PAUSED);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));

        ChatSubscription resumed = stubSubscription(10L, 1L);
        when(subscriptionService.resume(10L)).thenReturn(resumed);
        when(chatRepository.findById(100L)).thenReturn(Optional.of(stubChat(100L)));

        mockMvc.perform(patch("/dashboard/api/subscriptions/10/resume")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    @DisplayName("resume: ARCHIVED подписка → 409 (сервис бросает IllegalStateException про archived)")
    void resume_archivedSubscription_409() throws Exception {
        ChatSubscription archivedSub = stubSubscription(10L, 1L);
        archivedSub.setStatus(SubscriptionStatus.ARCHIVED);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(archivedSub));
        when(subscriptionService.resume(10L))
                .thenThrow(new IllegalStateException("archived subscription cannot be resumed"));

        mockMvc.perform(patch("/dashboard/api/subscriptions/10/resume")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isConflict());
    }

    // ─── DELETE ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("delete: ADMIN любую → 204")
    void delete_admin_anySubscription_204() throws Exception {
        ChatSubscription sub = stubSubscription(20L, 2L);
        when(subscriptionService.findById(20L)).thenReturn(Optional.of(sub));

        mockMvc.perform(delete("/dashboard/api/subscriptions/20")
                        .with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNoContent());

        verify(subscriptionService).delete(20L);
    }

    @Test
    @DisplayName("delete: USER own → 204")
    void delete_user_ownSubscription_204() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));

        mockMvc.perform(delete("/dashboard/api/subscriptions/10")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNoContent());

        verify(subscriptionService).delete(10L);
    }

    @Test
    @DisplayName("delete: USER foreign → 404 (anti-IDOR: не раскрывает существование)")
    void delete_user_foreignSubscription_404() throws Exception {
        ChatSubscription foreignSub = stubSubscription(20L, 2L);
        when(subscriptionService.findById(20L)).thenReturn(Optional.of(foreignSub));

        mockMvc.perform(delete("/dashboard/api/subscriptions/20")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    // ─── AUTH ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("list: USER без botUserId (unbound) → 401")
    void list_unboundUser_401() throws Exception {
        mockMvc.perform(get("/dashboard/api/subscriptions")
                        .with(DashboardTestUsers.controllerPrincipal(UNBOUND)))
                .andExpect(status().isUnauthorized());
    }

    // ─── GET happy path ──────────────────────────────────────────────────────

    @Test
    @DisplayName("get: USER видит свою подписку → 200 + SubscriptionDto")
    void getById_user_ownSubscription_200() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        when(chatRepository.findById(100L)).thenReturn(Optional.of(stubChatWithTitle(100L, "My Chat")));

        mockMvc.perform(get("/dashboard/api/subscriptions/10")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.chatDisplay").value("My Chat (100)"));
    }

    @Test
    @DisplayName("get: chat не найден в repository → display = chatRefId как строка")
    void getById_chatMissing_displayFallsBackToChatRefId() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        when(chatRepository.findById(100L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/dashboard/api/subscriptions/10")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chatDisplay").value("100"));
    }

    // ─── CREATE: error paths не покрытые ──────────────────────────────────────

    @Test
    @DisplayName("create: невалидный chatIdentifier (не публичный username/link) → 400")
    void create_invalidChatIdentifier_400() throws Exception {
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "bad chat id with spaces", 24, "09:00", Instant.parse("2026-04-23T09:00:00Z"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("create: числовой chatIdentifier → 400")
    void create_numericChatIdentifier_400() throws Exception {
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "100", 24, "09:00", Instant.parse("2026-04-23T09:00:00Z"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(chatUpserter);
    }

    @Test
    @DisplayName("create: DataIntegrityViolationException → 409 (race на UNIQUE constraint)")
    void create_dataIntegrityViolation_409() throws Exception {
        Instant sinceDate = Instant.parse("2026-04-23T09:00:00Z");
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "@valid_chat", 24, "09:00", sinceDate);

        Chat chat = stubChat(100L);
        when(chatUpserter.upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any())).thenReturn(chat);
        when(subscriptionService.create(anyLong(), anyLong(), anyInt(), anyString(), any()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("create: USER unbound (botUserId=null) → 401")
    void create_unboundUser_401() throws Exception {
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "100", 24, "09:00", Instant.parse("2026-04-23T09:00:00Z"));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(UNBOUND)).with(csrf()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("create: username-чат (@valid_chat) — chatUpserter получает username")
    void create_usernameChat_passesUsernameToUpserter() throws Exception {
        // BotInputParser.USERNAME_PATTERN требует [a-zA-Z][a-zA-Z0-9_]{3,} — минимум 4 символа
        Instant sinceDate = Instant.parse("2026-04-23T09:00:00Z");
        CreateSubscriptionRequest req = new CreateSubscriptionRequest(
                "@valid_chat", 24, "09:00", sinceDate);

        Chat chat = stubChat(100L);
        when(chatUpserter.upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any())).thenReturn(chat);
        when(subscriptionService.create(anyLong(), anyLong(), anyInt(), anyString(), any()))
                .thenReturn(stubSubscription(10L, 1L));

        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isCreated());

        verify(chatUpserter).upsert(eq("valid_chat"), eq("@valid_chat"), any(), any(), any());
    }

    // ─── PAUSE/RESUME/DELETE: NoSuchElementException paths ────────────────────

    @Test
    @DisplayName("pause: subscriptionService.pause бросает NoSuchElementException → 404")
    void pause_noSuchElement_404() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        when(subscriptionService.pause(10L))
                .thenThrow(new NoSuchElementException("subscription disappeared"));

        mockMvc.perform(patch("/dashboard/api/subscriptions/10/pause")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("resume: subscriptionService.resume бросает NoSuchElementException → 404")
    void resume_noSuchElement_404() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        when(subscriptionService.resume(10L))
                .thenThrow(new NoSuchElementException("subscription disappeared"));

        mockMvc.perform(patch("/dashboard/api/subscriptions/10/resume")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("delete: subscriptionService.delete бросает NoSuchElementException → 404")
    void delete_noSuchElement_404() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(sub));
        org.mockito.Mockito.doThrow(new NoSuchElementException("gone"))
                .when(subscriptionService).delete(10L);

        mockMvc.perform(delete("/dashboard/api/subscriptions/10")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("pause: подписка не найдена → 404 (requireVisible перехватывает)")
    void pause_subscriptionMissing_404() throws Exception {
        when(subscriptionService.findById(99L)).thenReturn(Optional.empty());

        mockMvc.perform(patch("/dashboard/api/subscriptions/99/pause")
                        .with(user(ADMIN)).with(csrf()))
                .andExpect(status().isNotFound());
    }

    // ─── toDtoList: formatChatDisplay + formatUserDisplay branches ────────────

    @Test
    @DisplayName("list ADMIN: chatTitle и username присутствуют — formatChatDisplay + formatUserDisplay покрыты")
    void listAdmin_chatTitleAndUsername_formatBranches() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        Page<ChatSubscription> page = new PageImpl<>(List.of(sub));
        when(subscriptionService.listAll(any(Pageable.class))).thenReturn(page);
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChatWithTitle(100L, "Chat Title")));
        when(botUserRepository.findAllById(any())).thenReturn(List.of(stubBotUser(1L, "alice", "Alice Smith")));

        mockMvc.perform(get("/dashboard/api/subscriptions").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].chatDisplay").value("Chat Title (100)"))
                .andExpect(jsonPath("$[0].userDisplay").value("@alice"));
    }

    @Test
    @DisplayName("list ADMIN: username=null, displayName заполнен — userDisplay=displayName")
    void listAdmin_displayNameOnly_formatUserDisplay() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        Page<ChatSubscription> page = new PageImpl<>(List.of(sub));
        when(subscriptionService.listAll(any(Pageable.class))).thenReturn(page);
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChat(100L)));
        when(botUserRepository.findAllById(any())).thenReturn(List.of(stubBotUser(1L, null, "Alice Smith")));

        mockMvc.perform(get("/dashboard/api/subscriptions").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].userDisplay").value("Alice Smith"));
    }

    @Test
    @DisplayName("list ADMIN: username=null, displayName=null — userDisplay=botUserId как строка")
    void listAdmin_noUsernameNoDisplay_userDisplayFromBotUserId() throws Exception {
        ChatSubscription sub = stubSubscription(10L, 1L);
        Page<ChatSubscription> page = new PageImpl<>(List.of(sub));
        when(subscriptionService.listAll(any(Pageable.class))).thenReturn(page);
        when(chatRepository.findAllById(any())).thenReturn(List.of(stubChat(100L)));
        when(botUserRepository.findAllById(any())).thenReturn(List.of(stubBotUser(1L, null, null)));

        mockMvc.perform(get("/dashboard/api/subscriptions").with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].userDisplay").value("1"));
    }

    @Test
    @DisplayName("list пустой результат → []")
    void list_emptyResult_returnsEmptyArray() throws Exception {
        when(subscriptionService.listForUser(1L)).thenReturn(List.of());

        mockMvc.perform(get("/dashboard/api/subscriptions").with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void adminCanRequestPageBeyondTheOriginalFiveHundredRows() throws Exception {
        when(subscriptionService.listAll(any(Pageable.class))).thenAnswer(invocation -> {
            Pageable page = invocation.getArgument(0);
            return new PageImpl<>(List.of(stubSubscription(page.getOffset() == 500 ? 1L : 501L, 2L)), page, 501);
        });
        mockMvc.perform(get("/dashboard/api/subscriptions").param("page", "1").param("size", "500")
                        .with(user(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(1))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.totalElements").value(501))
                .andExpect(jsonPath("$.number").value(1));
    }

    @Test
    void archivedPauseConflictIsRecoverableInTheDashboard() throws Exception {
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(stubSubscription(10L, 1L)));
        when(subscriptionService.pause(10L)).thenThrow(new IllegalStateException("archived"));
        mockMvc.perform(patch("/dashboard/api/subscriptions/10/pause").with(user(ADMIN)).with(csrf()))
                .andExpect(status().isConflict());
    }

    @Test
    void pagedListRejectsInvalidOffsetsBeforeAccessingStorage() throws Exception {
        for (String page : List.of("-1", "2147483647")) {
            mockMvc.perform(get("/dashboard/api/subscriptions").param("page", page).with(user(ADMIN)))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(subscriptionService);
    }

    @Test
    void pagedUserFilterRespectsScopeAndLimitsPageSize() throws Exception {
        var request = org.springframework.data.domain.PageRequest.of(0, 500,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "id"));
        when(subscriptionService.activeCount(1L)).thenReturn(3L);
        when(subscriptionService.scheduleAllowance(1L)).thenReturn(ScheduleAllowance.limited(5));
        when(subscriptionService.listForUser(1L, request))
                .thenReturn(new PageImpl<>(List.of(stubSubscription(1L, 1L)), request, 1));
        mockMvc.perform(get("/dashboard/api/subscriptions").param("userId", "999").param("page", "0")
                        .param("size", "2000").with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].botUserId").value(1))
                .andExpect(jsonPath("$.activeCount").value(3))
                .andExpect(jsonPath("$.scheduleLimit").value(5))
                .andExpect(jsonPath("$.scheduleUnlimited").value(false));
        verify(subscriptionService).listForUser(1L, request);
    }

    @Test
    void pagedUserListDistinguishesUnlimitedFromAdminAllUsers() throws Exception {
        var request = org.springframework.data.domain.PageRequest.of(0, 100,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "id"));
        when(subscriptionService.listForUser(1L, request)).thenReturn(new PageImpl<>(List.of(), request, 0));
        when(subscriptionService.scheduleAllowance(1L)).thenReturn(ScheduleAllowance.unbounded());
        mockMvc.perform(get("/dashboard/api/subscriptions").param("page", "0")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.scheduleUnlimited").value(true))
                .andExpect(jsonPath("$.scheduleLimit").doesNotExist());
        when(subscriptionService.listAll(request)).thenReturn(new PageImpl<>(List.of(), request, 0));
        mockMvc.perform(get("/dashboard/api/subscriptions").param("page", "0").with(user(ADMIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.scheduleUnlimited").doesNotExist())
                .andExpect(jsonPath("$.scheduleLimit").doesNotExist());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"https://t.me/valid_chat/12345678901",
            "https://t.me/valid_chat/0", "https://t.me/joinchat/invite"})
    void malformedTopicsAndPrivateInvitesAreRejectedBeforeTheSharedChatWrite(String input) throws Exception {
        when(chatUpserter.upsert(any(), any(), any(), any(), any())).thenReturn(stubChat(100L));
        when(subscriptionService.create(eq(1L), eq(100L), eq(24), eq("09:00"), any()))
                .thenReturn(stubSubscription(10L, 1L));
        var request = new CreateSubscriptionRequest(input, 24, "09:00", null);
        mockMvc.perform(post("/dashboard/api/subscriptions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)).with(csrf()))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(chatUpserter, subscriptionService);
    }

    @Test
    void legacySharedChatDisplayNeverReturnsAnotherUsersPrivateNote() throws Exception {
        when(subscriptionService.findById(10L)).thenReturn(Optional.of(stubSubscription(10L, 1L)));
        when(chatRepository.findById(100L)).thenReturn(Optional.of(Chat.builder().id(100L)
                .canonicalChatId("valid_chat").chatIdRaw("note-A https://t.me/valid_chat/371")
                .topicId(371).chatTitle("My Chat").build()));
        mockMvc.perform(get("/dashboard/api/subscriptions/10")
                        .with(DashboardTestUsers.controllerPrincipal(USER_1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chatDisplay").value("My Chat (@valid_chat/371)"));
    }
}
