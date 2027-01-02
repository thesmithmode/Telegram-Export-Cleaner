package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import static org.assertj.core.api.Assertions.assertThat;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import java.util.Locale;

import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;


/**
 * Integration-тесты HTML-страниц дашборда (Thymeleaf + Spring Security).
 * Проверяют: рендер login/error, root-redirect, защищённость overview,
 * наличие CSRF в login-форме, RBAC для users/user-detail страниц.
 */
@DashboardHttpTest
@DisplayName("DashboardPageController")
class DashboardPageControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();


    private static final DashboardUserDetails USER  = DashboardTestUsers.user("alice", 1L);
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();

    @Test
    @DisplayName("GET /dashboard/login — 200, показывает инструкцию открыть Telegram")
    void loginPageRenders() throws Exception {
        http.anonymous().get().uri("/dashboard/login").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("Открыть в Telegram"));
    }

    @Test
    @DisplayName("GET /dashboard/login?error=invalid — показывает сообщение об ошибке")
    void loginWithErrorFlag() throws Exception {
        http.anonymous().get().uri("/dashboard/login?error={p0}", "invalid").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("Sign-in verification failed"));
    }

    @Test
    @DisplayName("GET /dashboard/login?logout — показывает уведомление о выходе")
    void loginWithLogoutFlag() throws Exception {
        http.anonymous().get().uri("/dashboard/login?logout={p0}", "").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("signed out"));
    }

    @Test
    @DisplayName("GET /dashboard/ (anon) — 302 на login")
    void rootRedirectsAnonymousToLogin() throws Exception {
        http.anonymous().get().uri("/dashboard/").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/ (ADMIN) — 302 на /dashboard/overview")
    void rootRedirectsAdminToOverview() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/overview", url));
    }

    @Test
    @DisplayName("GET /dashboard/ (USER) — 403")
    void rootBlocksUser() throws Exception {
        http.as(USER).get().uri("/dashboard/").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/login (ADMIN) — 302 на /dashboard/overview")
    void loginRedirectsAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/login").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/overview", url));
    }

    @Test
    @DisplayName("GET /dashboard/login (legacy USER) — login shell")
    void loginShellForOldUserSession() throws Exception {
        http.as(USER).get().uri("/dashboard/login").exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("GET /dashboard/overview (anon) — 302 на login")
    void overviewRequiresAuth() throws Exception {
        http.anonymous().get().uri("/dashboard/overview").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/overview (ADMIN) — 200, KPI + period-filter + chart canvases")
    void overviewRendersForAdmin() throws Exception {
        // Явный Accept-Language — admin без botUserId резолвится через request.getLocale();
        // без locale() тест зависит от JVM default и нестабилен между CI/dev-машинами.
        http.as(ADMIN).get().uri("/dashboard/overview")
                .header("Accept-Language", new Locale("ru").toLanguageTag()).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("Обзор"))
                .value(html -> assertThat(html).contains("id=\"overview-errors\""))
                .value(html -> assertThat(html).contains("data-users=\"Пользователей\""))
                // KPI-grid со всеми четырьмя метриками
                .value(html -> assertThat(html).contains("kpi-grid"))
                .value(html -> assertThat(html).contains("kpi-exports"))
                .value(html -> assertThat(html).contains("kpi-messages"))
                .value(html -> assertThat(html).contains("kpi-bytes"))
                .value(html -> assertThat(html).contains("kpi-users"))
                // Период-фильтр (5 кнопок)
                .value(html -> assertThat(html).contains("period-filter"))
                .value(html -> assertThat(html).contains("data-period=\"all\""))
                .value(html -> assertThat(html).contains("data-period=\"month\""))
                .value(html -> assertThat(html).contains("data-period=\"day\""))
                .value(html -> assertThat(html).contains("aria-label=\"Активные пользователи за период\""))
                .value(html -> assertThat(html).contains("aria-label=\"Динамика экспортов\""))
                .value(html -> assertThat(html).contains("Типы среди крупнейших чатов и тем в кэше"))
                // Chart.js canvas'ы
                .value(html -> assertThat(html).contains("id=\"chart-timeseries\""))
                .value(html -> assertThat(html).contains("id=\"chart-status\""))
                .value(html -> assertThat(html).contains("id=\"chart-top-users\""))
                .value(html -> assertThat(html).contains("id=\"chart-top-chats\""))
                // Встроенный скрипт страницы
                .value(html -> assertThat(html).contains("dashboard/js/pages/overview.js"));
    }

    @Test
    @DisplayName("GET /dashboard/overview (USER) — 403")
    void overviewBlocksUser() throws Exception {
        http.as(USER).get().uri("/dashboard/overview").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/error — 200, generic error page")
    void errorPageRenders() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/error").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("error-wrap"));
    }

    // ─── PR-11: users / user-detail ──────────────────────────────────────────

    @Test
    @DisplayName("GET /dashboard/users (anon) — 302 на login")
    void usersRequiresAuth() throws Exception {
        http.anonymous().get().uri("/dashboard/users").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/users (USER) — 403")
    void usersBlockedForUser() throws Exception {
        http.as(USER).get().uri("/dashboard/users").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/users (ADMIN) — 200, рендерится таблица пользователей")
    void usersRendersForAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/users").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("data-table"))
                .value(html -> assertThat(html).contains("dashboard/js/pages/users.js"));
    }

    @Test
    @DisplayName("GET /dashboard/user/1 (ADMIN) — 200, рендерится карточка пользователя")
    void userDetailRendersForAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/user/1").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("kpi-grid"))
                .value(html -> assertThat(html).contains("id=\"retry-user-totals\""))
                .value(html -> assertThat(html).contains("id=\"retry-user-timeseries\""))
                .value(html -> assertThat(html).contains("id=\"retry-user-chats\""))
                .value(html -> assertThat(html).contains("dashboard/js/pages/user-detail.js"));
    }

    @Test
    @DisplayName("GET /dashboard/user/999 (USER) — 403")
    void userDetailBlockedForUser() throws Exception {
        http.as(USER).get().uri("/dashboard/user/999").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/user/1 (USER с тем же botUserId) — 403")
    void userDetailBlockedEvenForOwnIdForUser() throws Exception {
        // Даже собственные данные USER через панель недоступны.
        http.as(USER).get().uri("/dashboard/user/1").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/user/999 (ADMIN) — 200, ADMIN видит любого пользователя")
    void userDetailAccessibleForAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/user/999").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html");
    }

    @Test
    @DisplayName("GET /dashboard/user/1 (USER без botUserId) — 403")
    void userDetailBlockedForUnboundUser() throws Exception {
        http.as(DashboardTestUsers.unboundUser()).get().uri("/dashboard/user/1").exchange()
                .expectStatus().isForbidden();
    }

    // ─── PR-12: chats / events pages ─────────────────────────────────────────

    @Test
    @DisplayName("GET /dashboard/chats (anon) — 302 на login")
    void chatsRequiresAuth() throws Exception {
        http.anonymous().get().uri("/dashboard/chats").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/chats (ADMIN) — 200, рендерится таблица чатов + chart")
    void chatsRendersForAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/chats").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("data-table"))
                .value(html -> assertThat(html).contains("id=\"chart-top-chats\""))
                .value(html -> assertThat(html).contains("dashboard/js/pages/chats.js"));
    }

    @Test
    @DisplayName("GET /dashboard/chats (USER) — 403")
    void chatsBlockedForUser() throws Exception {
        http.as(USER).get().uri("/dashboard/chats").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("GET /dashboard/events (anon) — 302 на login")
    void eventsRequiresAuth() throws Exception {
        http.anonymous().get().uri("/dashboard/events").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/events (ADMIN) — 200, рендерится таблица событий")
    void eventsRendersForAdmin() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/events").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("data-table"))
                .value(html -> assertThat(html).contains("id=\"events-retry\""))
                .value(html -> assertThat(html).contains("data-loading=\""))
                .value(html -> assertThat(html).contains("data-error=\""))
                .value(html -> assertThat(html).contains("dashboard/js/pages/events.js"));
    }

    @Test
    @DisplayName("GET /dashboard/events (USER) — 403")
    void eventsBlockedForUser() throws Exception {
        http.as(USER).get().uri("/dashboard/events").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    void controllerRejectsAnonymousRootAndCrossUserDetailBeforePopulatingModel() {
        var controller = new DashboardPageController(new com.tcleaner.dashboard.security.BotUserAccessPolicy());
        var model = new org.springframework.ui.ExtendedModelMap();
        assertThat(controller.root(null)).isEqualTo("redirect:/dashboard/login");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.userDetail(2L, USER, model))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(model.containsAttribute("botUserId")).isFalse();
    }
}
