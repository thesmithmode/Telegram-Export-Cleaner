package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.domain.DashboardUser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import static org.assertj.core.api.Assertions.assertThat;

class TelegramOwnerSessionTest {
    @ParameterizedTest
    @CsvSource({"222,ADMIN,999", "999,USER,999", "999,ADMIN,222"})
    void inconsistentLoginCannotEstablishSession(long signedId, DashboardRole role, long storedId) {
        var user = DashboardUser.builder().telegramId(storedId).role(role).username("owner").build();
        var result = new TelegramLoginService.LoginResult(user, role);
        assertThat(TelegramAuthController.isOwnerLogin(result, signedId, 999L)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void consistentOwnerLoginIsAccepted() {
        var user = DashboardUser.builder().telegramId(999L).role(DashboardRole.ADMIN).username("owner").build();
        assertThat(TelegramAuthController.isOwnerLogin(
                new TelegramLoginService.LoginResult(user, DashboardRole.ADMIN), 999L, 999L)).isTrue();
    }
}

@com.tcleaner.dashboard.DashboardHttpTest
@org.springframework.context.annotation.Import(TelegramOwnerSessionHttpTest.Config.class)
class TelegramOwnerSessionHttpTest {
    private static final String TOKEN = "123456:OWNER_SESSION_TEST";
    private static final String MARKER = TelegramAuthController.class.getName() + ".telegramId";

    @org.springframework.boot.test.context.TestConfiguration
    static class Config {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        TelegramMiniAppAuthVerifier verifier() {
            return new TelegramMiniAppAuthVerifier(TOKEN, java.time.Clock.systemUTC());
        }
    }

    @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext application;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.data.redis.core.StringRedisTemplate redis;

    @org.junit.jupiter.api.Test
    void signedNonOwnerCannotEstablishSession() throws Exception {
        String data = TelegramAuthTestUtils.buildMiniAppInitData(TOKEN, 222L, "Other", null,
                java.time.Instant.now().getEpochSecond());
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var response = post(client, data, null);
            assertThat(response.statusCode()).isEqualTo(302);
            assertThat(response.headers().firstValue("Location").orElseThrow())
                    .endsWith("/dashboard/login?error=forbidden");
            assertThat(response.headers().allValues("Set-Cookie"))
                    .noneMatch(cookie -> cookie.startsWith("JSESSIONID="));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingContext", "emptyContext", "unauthenticated", "genericPrincipal",
            "previousOwner", "wrongRole", "wrongMarker"})
    void duplicateDoesNotRestoreIncompleteOrMismatchedSession(String scenario) throws Exception {
        String data = TelegramAuthTestUtils.buildMiniAppInitData(TOKEN, 999L,
                "Owner" + java.util.UUID.randomUUID().toString().replace("-", ""), null,
                java.time.Instant.now().getEpochSecond());
        var manager = ((org.apache.catalina.Context) ((org.springframework.boot.tomcat.TomcatWebServer)
                application.getWebServer()).getTomcat().getHost().findChild("")).getManager();
        org.apache.catalina.Session session = null;
        org.apache.catalina.Session initialSession = null;
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var initial = post(client, data, null);
            assertThat(initial.headers().firstValue("Location").orElseThrow()).endsWith("/dashboard/overview");
            String sessionCookie = initial.headers().allValues("Set-Cookie").stream()
                    .filter(cookie -> cookie.startsWith("JSESSIONID="))
                    .findFirst().orElseThrow();
            String initialId = sessionCookie.substring("JSESSIONID=".length()).split(";", 2)[0];
            initialSession = manager.findSession(initialId);
            assertThat(initialSession).isNotNull();
            session = manager.createSession(null);
            session.getSession().setAttribute(MARKER, scenario.equals("wrongMarker") ? 222L : 999L);
            var saved = SecurityContextHolder.createEmptyContext();
            var owner = DashboardTestUsers.admin();
            Object principal = switch (scenario) {
                case "genericPrincipal" -> "admin";
                case "previousOwner" -> DashboardTestUsers.admin(222L);
                case "wrongRole" -> new DashboardUserDetails("user", "", owner.getAuthorities(),
                        DashboardRole.USER, 999L, 999L);
                default -> owner;
            };
            if (!scenario.equals("emptyContext")) {
                saved.setAuthentication(scenario.equals("unauthenticated")
                        ? UsernamePasswordAuthenticationToken.unauthenticated(principal, null)
                        : UsernamePasswordAuthenticationToken.authenticated(principal, null, owner.getAuthorities()));
            }
            if (!scenario.equals("missingContext")) {
                session.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, saved);
            }
            var response = post(client, data, session.getId());
            assertThat(response.statusCode()).isEqualTo(302);
            assertThat(response.headers().firstValue("Location").orElseThrow())
                    .endsWith("/dashboard/login?error=invalid");
            assertThat(session.isValid()).isFalse();
            assertThat(response.headers().allValues("Set-Cookie"))
                    .anyMatch(cookie -> cookie.startsWith("tg_uid=") && TelegramLoginFixture.deletesCookie(cookie));
        } finally {
            if (session != null && session.isValid()) session.expire();
            if (initialSession != null && initialSession.isValid()) initialSession.expire();
            redis.delete("tg:nonce:" + TelegramMiniAppLoginData.parse(data).hash().toLowerCase(java.util.Locale.ROOT));
        }
    }

    private java.net.http.HttpResponse<String> post(java.net.http.HttpClient client, String data, String session)
            throws Exception {
        String form = "initData=" + java.net.URLEncoder.encode(data, java.nio.charset.StandardCharsets.UTF_8);
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        "http://127.0.0.1:" + port + "/dashboard/login/telegram"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form));
        if (session != null) request.header("Cookie", "JSESSIONID=" + session);
        return client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }
}
