package com.tcleaner.dashboard;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;


/**
 * Интеграционные тесты безопасности: два SecurityFilterChain работают независимо.
 * Dashboard-цепочка требует аутентификацию; API-цепочка остаётся STATELESS.
 */
@DashboardHttpTest
@DisplayName("Dashboard Security Integration")
class DashboardSecurityIntegrationTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();


    // ─── Dashboard chain: неаутентифицированный доступ ───────────────────────

    @Test
    @DisplayName("GET /dashboard/overview без аутентификации → 302 redirect на login")
    void unauthenticatedDashboardRedirectsToLogin() throws Exception {
        http.anonymous().get().uri("/dashboard/overview").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/login без аутентификации → не 401/403 (permitAll)")
    void loginPageIsPermitted() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange().expectStatus().isOk();
    }

    // ─── Dashboard RBAC ───────────────────────────────────────────────────────

    @Test
    @DisplayName("USER не может открыть /dashboard/api/stats/users → 403")
    void userForbiddenFromUsersEndpoint() throws Exception {
        http.as(DashboardTestUsers.user("bob", 42)).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("Проверенный владелец видит /dashboard/api/stats/users")
    void adminCanAccessUsersEndpoint() throws Exception {
        http.as(DashboardTestUsers.admin()).get().uri("/dashboard/api/stats/users").exchange().expectStatus().isOk();
    }

    @Test
    void exportAccountSnapshotIsOwnerOnlyEvenWhenTelemetryIsUnavailable() throws Exception {
        var endpoint = "/dashboard/api/admin/system-health";
        http.anonymous().get().uri(endpoint).exchange().expectStatus().is3xxRedirection();
        http.as(DashboardTestUsers.admin(1001L)).get().uri(endpoint).exchange().expectStatus().isForbidden();
        http.as(DashboardTestUsers.admin()).get().uri(endpoint).exchange()
                .expectStatus().isOk()
                .expectHeader().value("Cache-Control", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("no-store")))
                .expectBody().jsonPath("$.available").isBoolean();
    }

    @Test
    void previousOwnerLosesAccessEvenIfHisSessionStillHasAdminRole() throws Exception {
        var old = DashboardTestUsers.admin(1001L);
        http.as(old).get().uri("/dashboard/api/stats/users").exchange()
                .expectStatus().isForbidden();
        http.as(old).get().uri("/dashboard/login").exchange()
                .expectStatus().isOk();
    }

    // ─── API chain: прежнее поведение не сломано ─────────────────────────────

    @Test
    @DisplayName("GET /api/health → 200 (API chain работает)")
    void apiHealthStillAvailable() throws Exception {
        http.anonymous().get().uri("/api/health").exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("GET /api/health → без JSESSIONID (API chain STATELESS)")
    void apiIsStateless() throws Exception {
        http.anonymous().get().uri("/api/health").exchange()
                .expectHeader().doesNotExist("Set-Cookie");
    }

    @Test
    @DisplayName("GET /api/health → Content-Security-Policy сохранён")
    void apiCspPreserved() throws Exception {
        http.anonymous().get().uri("/api/health").exchange()
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("default-src 'none'")));
    }

    @Test
    @DisplayName("GET /dashboard/login/telegram без аутентификации → не 401/403 (permitAll)")
    void telegramCallbackIsPermitted() throws Exception {
        http.anonymous().get()
                .uri("/dashboard/login/telegram?id={p0}&auth_date={p1}&hash={p2}", "1", "1", "bad")
                .exchange().expectStatus().isEqualTo(405);
    }

    @Test
    @DisplayName("dashboard CSP содержит разрешение для telegram.org")
    void dashboardCspContainsTelegramOrg() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("https://telegram.org")))
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("style-src 'self';")))
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("'unsafe-inline'"))));
    }

    @Test
    @DisplayName("Mini App CSP содержит frame-ancestors для Telegram Web iframe")
    void miniAppCspAllowsTelegramFrameAncestors() throws Exception {
        http.anonymous().get().uri("/dashboard/mini-app").exchange()
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("frame-ancestors 'self' https://web.telegram.org")));
    }

    @Test
    @DisplayName("обычный dashboard CSP запрещает embedding")
    void dashboardCspDisallowsFrameAncestors() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.containsString("frame-ancestors 'none'")))
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("frame-ancestors 'self' https://web.telegram.org"))));
    }

    @Test
    @DisplayName("dashboard CSP не содержит устаревший frame-src oauth.telegram.org")
    void dashboardCspDoesNotContainLoginWidgetFrameSrc() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectHeader().value("Content-Security-Policy", value -> org.hamcrest.MatcherAssert.assertThat(value, org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("oauth.telegram.org"))));
    }

    @Test
    @DisplayName("обычный dashboard отправляет X-Frame-Options DENY")
    void dashboardSendsDenyXFrameOptions() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectHeader().valueEquals("X-Frame-Options", "DENY");
    }

    @Test
    @DisplayName("Mini App не отправляет X-Frame-Options (использует route-scoped frame-ancestors CSP)")
    void miniAppDoesNotSendXFrameOptions() throws Exception {
        http.anonymous().get().uri("/dashboard/mini-app").exchange()
                .expectHeader().doesNotExist("X-Frame-Options");
    }

    @Test
    @DisplayName("GET /dashboard/js/mini-app.js → 200 (статический ресурс раздаётся без аутентификации)")
    void miniAppJsIsPermitted() throws Exception {
        http.anonymous().get().uri("/dashboard/js/mini-app.js").exchange()
                .expectStatus().isOk();
    }
}
