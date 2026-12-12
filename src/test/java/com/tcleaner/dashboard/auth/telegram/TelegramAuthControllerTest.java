package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.DashboardUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "dashboard.auth.admin.telegram-id=999",
        "dashboard.auth.bootstrap.enabled=false"
})
@DirtiesContext
@DisplayName("TelegramAuthController")
class TelegramAuthControllerTest {

    private static final String TOKEN = "123456:TEST_BOT_TOKEN";
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.ofEpochSecond(1_000_100L), ZoneOffset.UTC);

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        Clock testClock() {
            return FIXED_CLOCK;
        }

        @Bean
        @Primary
        TelegramMiniAppAuthVerifier testTelegramMiniAppAuthVerifier() {
            return new TelegramMiniAppAuthVerifier(TOKEN, FIXED_CLOCK);
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    BotUserRepository botUsers;
    @Autowired
    DashboardUserRepository dashboardUsers;
    @MockitoBean
    TelegramExporter exporter;

    // Redis в CI не запущен (см. application-test.properties — RedisAutoConfiguration
    // отключена для !testcontainers). Без mock'а реальный setIfAbsent бросает
    // RedisConnectionFailureException → fail-closed nonce-check (TD-001) отдаёт
    // редирект на ?error=infra и happy-path тесты падают. До фикса TD-001
    // silent-except маскировал эту проблему.
    @MockitoBean
    StringRedisTemplate redis;
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> redisOps = org.mockito.Mockito.mock(ValueOperations.class);

    @BeforeEach
    void cleanDb() {
        dashboardUsers.deleteAll();
        botUsers.deleteAll();
        when(redis.opsForValue()).thenReturn(redisOps);
        when(redisOps.setIfAbsent(anyString(), eq("1"), any(java.time.Duration.class))).thenReturn(true);
    }

    private String buildInitData(long id, String firstName, String username, long authDate) throws Exception {
        return TelegramAuthTestUtils.buildMiniAppInitData(TOKEN, id, firstName, username, authDate);
    }

    @Test
    @DisplayName("admin login создаёт сессию и редиректит на /dashboard/overview")
    void adminLoginSucceeds() throws Exception {
        String initData = buildInitData(999L, "Admin", null, 1_000_000L);

        mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", initData))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/dashboard/overview"));

        assertThat(dashboardUsers.findByTelegramId(999L)).isPresent();
    }

    @Test
    @DisplayName("login ставит readable cookie tg_uid=<user.id> (для identity-guard на клиенте)")
    void loginSetsTgUidCookie() throws Exception {
        String initData = buildInitData(999L, "Admin", null, 1_000_000L);

        Cookie tgUid = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", initData))
                .andExpect(status().is3xxRedirection())
                .andExpect(cookie().exists("tg_uid"))
                .andExpect(cookie().value("tg_uid", "999"))
                .andExpect(cookie().httpOnly("tg_uid", false))
                .andExpect(cookie().path("tg_uid", "/dashboard"))
                .andReturn().getResponse().getCookie("tg_uid");

        assertThat(tgUid).isNotNull();
        assertThat(tgUid.getAttribute("SameSite")).isEqualToIgnoringCase("Lax");
    }

    @Test
    void otherTelegramAccountCannotReuseAdminWebViewSession() throws Exception {
        var result = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(999L, "Admin", null, 1_000_000L)))
                .andExpect(cookie().value("tg_uid", "999"))
                .andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) result.getRequest().getSession(false);
        mvc.perform(post("/dashboard/login/telegram").session(session)
                        .param("initData", buildInitData(222L, "Stranger", null, 1_000_050L)))
                .andExpect(redirectedUrl("/dashboard/login?error=forbidden"))
                .andExpect(cookie().maxAge("tg_uid", 0));
        assertThat(session.isInvalid()).isTrue();
        assertThat(dashboardUsers.findByTelegramId(222L)).isEmpty();
    }

    @Test
    void duplicateVerifiedLoginKeepsOnlyTheExistingAdminSession() throws Exception {
        when(redisOps.setIfAbsent(anyString(), eq("1"), any(java.time.Duration.class))).thenReturn(true, false, false);
        String signed = buildInitData(999L, "Admin", null, 1_000_000L);
        var first = mvc.perform(post("/dashboard/login/telegram").param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) first.getRequest().getSession(false);

        var repeated = mvc.perform(post("/dashboard/login/telegram").session(session).param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        assertThat(session.isInvalid()).isFalse();
        assertThat(repeated.getRequest().getSession(false)).isSameAs(session);

        mvc.perform(post("/dashboard/login/telegram").param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"));
    }

    @Test
    void malformedSignedAuthDateStillClearsExistingAdminSession() throws Exception {
        var result = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(999L, "Admin", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) result.getRequest().getSession(false);
        String signed = TelegramAuthTestUtils.buildInitData(TOKEN,
                java.util.Map.of("auth_date", "invalid", "user", "{\"id\":999}"));
        mvc.perform(post("/dashboard/login/telegram").session(session).param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"))
                .andExpect(cookie().maxAge("tg_uid", 0));
        assertThat(session.isInvalid()).isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"none", "empty", "legacy", "same", "other"})
    void signedOwnerRotatesAnyPreexistingSession(String state) throws Exception {
        var session = new org.springframework.mock.web.MockHttpSession();
        var context = new org.springframework.security.core.context.SecurityContextImpl();
        switch (state) {
            case "none" -> { }
            case "empty" -> session.setAttribute("SPRING_SECURITY_CONTEXT", context);
            default -> {
                Object principal = switch (state) {
                    case "legacy" -> "legacy";
                    case "same", "other" -> new com.tcleaner.dashboard.auth.DashboardUserDetails(
                            "fixture", "", java.util.List.of(),
                            com.tcleaner.dashboard.domain.DashboardRole.ADMIN,
                            state.equals("same") ? 999L : 444L);
                    default -> throw new AssertionError(state);
                };
                context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        principal, null, java.util.List.of()));
                session.setAttribute("SPRING_SECURITY_CONTEXT", context);
            }
        }
        var result = mvc.perform(post("/dashboard/login/telegram").session(session)
                        .param("initData", buildInitData(999L, "Admin", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/overview"))
                .andExpect(cookie().value("tg_uid", "999")).andReturn();
        assertThat(session.isInvalid()).isTrue();
        assertThat(result.getRequest().getSession(false)).isNotSameAs(session);
    }

    @Test
    void expiredAccountSwitchClearsAdminSessionEvenWithAdminIdentityCookie() throws Exception {
        var result = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(999L, "Admin", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) result.getRequest().getSession(false);
        mvc.perform(post("/dashboard/login/telegram").session(session).cookie(new Cookie("tg_uid", "999"))
                        .param("initData", buildInitData(222L, "Stranger", null, 999_000L)))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"))
                .andExpect(cookie().maxAge("tg_uid", 0));
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void claimedAdminIdentityCannotOverrideSignedTelegramId() throws Exception {
        String signed = buildInitData(222L, "Stranger", null, 1_000_000L);
        mvc.perform(post("/dashboard/login/telegram").cookie(new Cookie("tg_uid", "999"))
                        .param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/login?error=forbidden"));
        mvc.perform(post("/dashboard/login/telegram").cookie(new Cookie("tg_uid", "999"))
                        .param("initData", signed.replace("222", "999")))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"));
        assertThat(dashboardUsers.findByTelegramId(999L)).isEmpty();
    }

    @Test
    void knownBotUserCannotLogInOrModifyTheirBotRecordThroughDashboard() throws Exception {
        Instant firstSeen = Instant.ofEpochSecond(500_000L);
        botUsers.save(BotUser.builder().botUserId(111L).username("johnny")
                .displayName("John").firstSeen(firstSeen).lastSeen(firstSeen)
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(111L, "John", "johnny", 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/login?error=forbidden"));
        assertThat(dashboardUsers.findByTelegramId(111L)).isEmpty();
        assertThat(botUsers.findById(111L)).hasValueSatisfying(b -> assertThat(b.getLastSeen()).isEqualTo(firstSeen));
    }

    @Test
    void unknownTelegramAccountCannotCreateDashboardUser() throws Exception {
        mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(222L, "Stranger", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/login?error=forbidden"));
        assertThat(dashboardUsers.findByTelegramId(222L)).isEmpty();
        assertThat(botUsers.findById(222L)).isEmpty();
    }

    @Test
    void forbiddenTelegramAccountSeesAccessDeniedWithoutDashboardInstructions() throws Exception {
        String deniedUrl = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(222L, "Stranger", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/login?error=forbidden"))
                .andReturn().getResponse().getRedirectedUrl();
        mvc.perform(get(deniedUrl))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("does not have access")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("<strong>Dashboard</strong>"))));
    }

    @Test
    @DisplayName("невалидный hash отклоняется")
    void invalidHashRejected() throws Exception {
        mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", "auth_date=1000000&id=999&first_name=Admin&hash=deadbeef"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"));
    }

    @Test
    @DisplayName("повторный вход обновляет username")
    void secondLoginUpdatesUsername() throws Exception {
        adminLoginSucceeds();

        String initData2 = buildInitData(999L, "Admin", "newname", 1_000_050L);
        mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", initData2))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/dashboard/overview"));

        assertThat(dashboardUsers.findByTelegramId(999L))
                .isPresent()
                .hasValueSatisfying(u -> assertThat(u.getUsername()).isEqualTo("newname"));
        assertThat(dashboardUsers.findAllByRole(
                com.tcleaner.dashboard.domain.DashboardRole.ADMIN)).hasSize(1);
    }

    @Test
    void administratorReauthenticationRotatesSession() throws Exception {
        var first = mvc.perform(post("/dashboard/login/telegram")
                        .param("initData", buildInitData(999L, "Admin", null, 1_000_000L)))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) first.getRequest().getSession(false);
        var second = mvc.perform(post("/dashboard/login/telegram").session(session)
                        .param("initData", buildInitData(999L, "Admin", "renamed", 1_000_050L)))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        assertThat(session.isInvalid()).isTrue();
        assertThat(second.getRequest().getSession(false)).isNotSameAs(session);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"id\":999.5}", "{\"id\":18446744073709552615}", "{\"id\":222,\"id\":999}",
            "{\"id\":999} {\"id\":222}", "null"
    })
    void ambiguousOrNonIntegerIdentityDoesNotBecomeAnOwner(String userJson) throws Exception {
        String signed = TelegramAuthTestUtils.buildInitData(TOKEN,
                java.util.Map.of("auth_date", "1000000", "user", userJson));
        mvc.perform(post("/dashboard/login/telegram").param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"));
        assertThat(dashboardUsers.findByTelegramId(999L)).isEmpty();
    }

    @Test
    void ownerLoginGrantsAccessButRepeatedFieldsAreNotAccepted() throws Exception {
        String signed = buildInitData(999L, "Owner", null, 1_000_000L);
        var login = mvc.perform(post("/dashboard/login/telegram").param("initData", signed))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) login.getRequest().getSession(false);
        mvc.perform(get("/dashboard/api/me").session(session)).andExpect(status().isOk());
        mvc.perform(post("/dashboard/login/telegram").session(session)
                        .param("initData", signed + "&auth_date=1000000"))
                .andExpect(redirectedUrl("/dashboard/login?error=invalid"));
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void logoutRequiresCsrfAndClearsDashboardCookiesAndOwnerSession() throws Exception {
        var login = mvc.perform(post("/dashboard/login/telegram").secure(true)
                        .param("initData", buildInitData(999L, "Owner", null, 1_000_000L)))
                .andExpect(cookie().secure("tg_uid", true))
                .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
        var session = (org.springframework.mock.web.MockHttpSession) login.getRequest().getSession(false);
        mvc.perform(post("/dashboard/logout").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/dashboard/api/me").session(session)).andExpect(status().isOk());
        var logout = mvc.perform(post("/dashboard/logout").secure(true).session(session)
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(redirectedUrl("/dashboard/login?logout")).andReturn();
        assertThat(session.isInvalid()).isTrue();
        assertThat(logout.getResponse().getCookies())
                .filteredOn(c -> "/dashboard".equals(c.getPath()) && c.getMaxAge() == 0 && c.getSecure())
                .extracting(Cookie::getName).contains("JSESSIONID", "tg_uid");
    }

    @Test
    void missingOrRepeatedFormFieldEndsOldSession() throws Exception {
        String signed = buildInitData(999L, "Owner", null, 1_000_000L);
        for (boolean missing : new boolean[]{true, false}) {
            var form = post("/dashboard/login/telegram");
            if (!missing) {
                form.param("initData", signed, signed);
            }
            var login = mvc.perform(post("/dashboard/login/telegram").param("initData", signed))
                    .andExpect(redirectedUrl("/dashboard/overview")).andReturn();
            var session = (org.springframework.mock.web.MockHttpSession) login.getRequest().getSession(false);
            mvc.perform(form.session(session))
                    .andExpect(missing ? status().isBadRequest() : redirectedUrl("/dashboard/login?error=invalid"))
                    .andExpect(cookie().maxAge("tg_uid", 0));
            assertThat(session.isInvalid()).isTrue();
        }
    }
}
