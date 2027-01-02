package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.DashboardUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;

@com.tcleaner.dashboard.DashboardHttpTest
@org.springframework.context.annotation.Import(TelegramAuthControllerTest.TestConfig.class)
class TelegramAuthControllerTest extends TelegramLoginFixture {
    private static final java.time.Clock CLOCK = java.time.Clock.systemUTC();

    @org.springframework.boot.test.context.TestConfiguration
    static class TestConfig {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        java.time.Clock clock() { return CLOCK; }
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        TelegramMiniAppAuthVerifier verifier() { return new TelegramMiniAppAuthVerifier(TOKEN, CLOCK); }
    }

    private static final String TOKEN = "123456:TEST_BOT_TOKEN";
    @Autowired BotUserRepository botUsers;
    @Autowired DashboardUserRepository dashboardUsers;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
    private final java.util.Set<String> nonces = new java.util.HashSet<>();
    @BeforeEach void cleanDb() {
        dashboardUsers.deleteAll();
        botUsers.deleteAll();
    }

    @org.junit.jupiter.api.AfterEach void closeClient() {
        client.close();
        sessions.stream().filter(org.apache.catalina.Session::isValid).forEach(org.apache.catalina.Session::expire);
        nonces.forEach(redis::delete);
    }

    private String signed(long id, String first, String username) throws Exception {
        return build(id, first, username, Instant.now().getEpochSecond() - 100);
    }

    private String build(long id, String first, String username, long timestamp) throws Exception {
        String data = TelegramAuthTestUtils.buildMiniAppInitData(TOKEN, id,
                first + java.util.UUID.randomUUID().toString().replace("-", ""), username, timestamp);
        nonces.add("tg:nonce:" + TelegramMiniAppLoginData.parse(data).hash().toLowerCase(java.util.Locale.ROOT));
        return data;
    }

    private void redirected(java.net.http.HttpResponse<String> response, String path) {
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(java.net.URI.create(response.headers().firstValue("Location").orElseThrow()).getPath()
                + (java.net.URI.create(response.headers().firstValue("Location").orElseThrow()).getQuery() == null
                ? "" : "?" + java.net.URI.create(response.headers().firstValue("Location").orElseThrow()).getQuery()))
                .isEqualTo(path);
    }

    @Test void invalidHashRejected() throws Exception {
        redirected(post("auth_date=1000000&id=999&first_name=Admin&hash=deadbeef", null),
                "/dashboard/login?error=invalid");
    }

    @Test void knownBotUserCannotLogInOrModifyTheirBotRecordThroughDashboard() throws Exception {
        Instant firstSeen = Instant.ofEpochSecond(500_000L);
        botUsers.save(BotUser.builder().botUserId(111L).username("johnny")
                .displayName("John").firstSeen(firstSeen).lastSeen(firstSeen)
                .totalExports(0).totalMessages(0L).totalBytes(0L).build());
        redirected(post(signed(111L, "John", "johnny"), null), "/dashboard/login?error=forbidden");
        assertThat(dashboardUsers.findByTelegramId(111L)).isEmpty();
        assertThat(botUsers.findById(111L)).hasValueSatisfying(b -> assertThat(b.getLastSeen()).isEqualTo(firstSeen));
    }

    @Test void unknownTelegramAccountCannotCreateDashboardUser() throws Exception {
        redirected(post(signed(222L, "Stranger", null), null), "/dashboard/login?error=forbidden");
        assertThat(dashboardUsers.findByTelegramId(222L)).isEmpty();
        assertThat(botUsers.findById(222L)).isEmpty();
    }

    @Test void claimedAdminIdentityCannotOverrideSignedTelegramId() throws Exception {
        String data = signed(222L, "Stranger", null);
        redirected(post(data, "tg_uid=999"), "/dashboard/login?error=forbidden");
        redirected(post(data.replace("222", "999"), "tg_uid=999"), "/dashboard/login?error=invalid");
        assertThat(dashboardUsers.findByTelegramId(999L)).isEmpty();
    }

    @Test void forbiddenTelegramAccountSeesAccessDeniedWithoutDashboardInstructions() throws Exception {
        var denied = post(signed(222L, "Stranger", null), null);
        redirected(denied, "/dashboard/login?error=forbidden");
        var uri = java.net.URI.create("https://127.0.0.1:" + port)
                .resolve(denied.headers().firstValue("Location").orElseThrow());
        var page = client.send(java.net.http.HttpRequest.newBuilder(uri).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("does not have access").doesNotContain("<strong>Dashboard</strong>");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"id\":999.5}", "{\"id\":18446744073709552615}", "{\"id\":222,\"id\":999}",
            "{\"id\":999} {\"id\":222}", "null"
    })
    void ambiguousOrNonIntegerIdentityDoesNotBecomeAnOwner(String userJson) throws Exception {
        String data = TelegramAuthTestUtils.buildInitData(TOKEN,
                java.util.Map.of("auth_date", Long.toString(Instant.now().getEpochSecond()), "user", userJson));
        redirected(post(data, null), "/dashboard/login?error=invalid");
        assertThat(dashboardUsers.findByTelegramId(999L)).isEmpty();
    }
    private void clearedIdentity(java.net.http.HttpResponse<String> response) {
        assertThat(response.headers().allValues("Set-Cookie"))
                .anyMatch(value -> value.startsWith("tg_uid=") && TelegramLoginFixture.deletesCookie(value));
    }

    @Test void adminLoginSucceeds() throws Exception {
        redirected(post(signed(999L, "Admin", null), null), "/dashboard/overview");
        assertThat(dashboardUsers.findByTelegramId(999L)).isPresent();
    }

    @Test void loginSetsTgUidCookie() throws Exception {
        var response = post(signed(999L, "Admin", null), null);
        redirected(response, "/dashboard/overview");
        String identity = response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("tg_uid=")).findFirst().orElseThrow();
        assertThat(identity).contains("tg_uid=999", "Path=/dashboard", "SameSite=Lax")
                .doesNotContainIgnoringCase("HttpOnly");
        session(response);
    }

    @Test void otherTelegramAccountCannotReuseAdminWebViewSession() throws Exception {
        var login = post(signed(999L, "Admin", null), null);
        assertThat(login.headers().allValues("Set-Cookie")).anyMatch(value -> value.startsWith("tg_uid=999"));
        var session = session(login);
        var response = post(signed(222L, "Stranger", null), cookie(session));
        redirected(response, "/dashboard/login?error=forbidden");
        clearedIdentity(response);
        assertThat(session.isValid()).isFalse();
        assertThat(dashboardUsers.findByTelegramId(222L)).isEmpty();
    }

    @Test void duplicateVerifiedLoginKeepsOnlyTheExistingAdminSession() throws Exception {
        String data = signed(999L, "Admin", null);
        var first = post(data, null);
        redirected(first, "/dashboard/overview");
        var session = session(first);
        var repeated = post(data, cookie(session));
        redirected(repeated, "/dashboard/overview");
        assertThat(session.isValid()).isTrue();
        assertThat(manager().findSession(session.getId())).isSameAs(session);
        redirected(post(data, null), "/dashboard/login?error=invalid");
    }

    @Test void malformedSignedAuthDateStillClearsExistingAdminSession() throws Exception {
        var first = post(signed(999L, "Admin", null), null);
        redirected(first, "/dashboard/overview");
        var session = session(first);
        String data = TelegramAuthTestUtils.buildInitData(TOKEN,
                java.util.Map.of("auth_date", "invalid", "user", "{\"id\":999}"));
        var result = post(data, cookie(session));
        redirected(result, "/dashboard/login?error=invalid");
        clearedIdentity(result);
        assertThat(session.isValid()).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"none", "empty", "legacy", "same", "other"})
    void signedOwnerRotatesAnyPreexistingSession(String state) throws Exception {
        var session = manager().createSession(null);
        sessions.add(session);
        var context = new org.springframework.security.core.context.SecurityContextImpl();
        switch (state) {
            case "none" -> { }
            case "empty" -> session.getSession().setAttribute("SPRING_SECURITY_CONTEXT", context);
            default -> {
                Object principal = state.equals("legacy") ? "legacy" :
                        new com.tcleaner.dashboard.auth.DashboardUserDetails("fixture", "", java.util.List.of(),
                                com.tcleaner.dashboard.domain.DashboardRole.ADMIN, state.equals("same") ? 999L : 444L);
                context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        principal, null, java.util.List.of()));
                session.getSession().setAttribute("SPRING_SECURITY_CONTEXT", context);
            }
        }
        var response = post(signed(999L, "Admin", null), cookie(session));
        redirected(response, "/dashboard/overview");
        assertThat(response.headers().allValues("Set-Cookie")).anyMatch(value -> value.startsWith("tg_uid=999"));
        assertThat(session.isValid()).isFalse();
        assertThat(session(response)).isNotSameAs(session);
    }

    @Test void expiredAccountSwitchClearsAdminSessionEvenWithAdminIdentityCookie() throws Exception {
        var first = post(signed(999L, "Admin", null), null);
        redirected(first, "/dashboard/overview");
        var session = session(first);
        var response = post(build(222L, "Stranger", null, Instant.now().getEpochSecond() - 1_100), cookie(session) + "; tg_uid=999");
        redirected(response, "/dashboard/login?error=invalid");
        clearedIdentity(response);
        assertThat(session.isValid()).isFalse();
    }

    @Test void secondLoginUpdatesUsername() throws Exception {
        adminLoginSucceeds();
        redirected(post(build(999L, "Admin", "newname", Instant.now().getEpochSecond() - 50), null), "/dashboard/overview");
        assertThat(dashboardUsers.findByTelegramId(999L)).isPresent()
                .hasValueSatisfying(user -> assertThat(user.getUsername()).isEqualTo("newname"));
        assertThat(dashboardUsers.findAllByRole(com.tcleaner.dashboard.domain.DashboardRole.ADMIN)).hasSize(1);
    }

    @Test void administratorReauthenticationRotatesSession() throws Exception {
        var first = post(signed(999L, "Admin", null), null);
        redirected(first, "/dashboard/overview");
        var session = session(first);
        var second = post(build(999L, "Admin", "renamed", Instant.now().getEpochSecond() - 50), cookie(session));
        redirected(second, "/dashboard/overview");
        assertThat(session.isValid()).isFalse();
        assertThat(session(second)).isNotSameAs(session);
    }

    @Test void ownerLoginGrantsAccessButRepeatedFieldsAreNotAccepted() throws Exception {
        String data = signed(999L, "Owner", null);
        var first = post(data, null);
        redirected(first, "/dashboard/overview");
        var session = session(first);
        assertThat(get("/dashboard/api/me", session).statusCode()).isEqualTo(200);
        redirected(post(data + "&auth_date=1000000", cookie(session)), "/dashboard/login?error=invalid");
        assertThat(session.isValid()).isFalse();
    }

    @Test void logoutRequiresCsrfAndClearsDashboardCookiesAndOwnerSession() throws Exception {
        var first = post(signed(999L, "Owner", null), null);
        redirected(first, "/dashboard/overview");
        assertThat(first.headers().allValues("Set-Cookie"))
                .anyMatch(value -> value.startsWith("tg_uid=999") && value.contains("Secure"));
        var session = session(first);
        assertThat(form("/dashboard/logout", "", cookie(session), null).statusCode()).isEqualTo(403);
        assertThat(get("/dashboard/api/me", session).statusCode()).isEqualTo(200);
        var page = get("/dashboard/overview", session);
        assertThat(page.statusCode()).isEqualTo(200);
        var matcher = java.util.regex.Pattern.compile("<meta name=\"_csrf\" content=\"([^\"]+)\"").matcher(page.body());
        assertThat(matcher.find()).isTrue();
        var logout = form("/dashboard/logout", "", cookie(session), matcher.group(1));
        redirected(logout, "/dashboard/login?logout");
        assertThat(session.isValid()).isFalse();
        var cookies = logout.headers().allValues("Set-Cookie");
        for (String name : java.util.List.of("JSESSIONID", "tg_uid")) {
            assertThat(cookies).anyMatch(value -> value.startsWith(name + "=") && value.contains("Path=/dashboard")
                    && TelegramLoginFixture.deletesCookie(value) && value.contains("Secure"));
        }
    }

    @Test void missingOrRepeatedFormFieldEndsOldSession() throws Exception {
        for (boolean missing : new boolean[]{true, false}) {
            String data = signed(999L, "Owner", null);
            var first = post(data, null);
            redirected(first, "/dashboard/overview");
            var session = session(first);
            String body = missing ? "" : "initData=" + encode(data) + "&initData=" + encode(data);
            var response = form("/dashboard/login/telegram", body, cookie(session), null);
            if (missing) assertThat(response.statusCode()).isEqualTo(400);
            else redirected(response, "/dashboard/login?error=invalid");
            clearedIdentity(response);
            assertThat(session.isValid()).isFalse();
        }
    }

}
