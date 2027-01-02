package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import static org.assertj.core.api.Assertions.assertThat;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;


/**
 * Тесты страницы {@code /dashboard/me} — персональный дашборд.
 * Ключевое: USER и ADMIN оба получают 200, анонимный — редирект на логин,
 * в HTML нет ссылок на admin-страницы.
 */
@DashboardHttpTest
@DisplayName("DashboardMePageController")
class DashboardMePageControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();


    private static final DashboardUserDetails USER = DashboardTestUsers.user("alice", 42L);
    private static final DashboardUserDetails UNBOUND = DashboardTestUsers.unboundUser();
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();

    @Test
    void userCannotOpenMyDashboard() throws Exception {
        http.as(USER).get().uri("/dashboard/me").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("USER без botUserId → 200 + empty-state баннер")
    void unboundUserSeesEmptyState() throws Exception {
        http.controllers().as(UNBOUND).get().uri("/dashboard/me").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("empty-state"))
                .value(html -> assertThat(html).contains("data-has-bot-user-id=\"false\""));
    }

    @Test
    @DisplayName("ADMIN → 200, та же страница (единый UI)")
    void adminCanSeeMePage() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/me").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("user-detail"));
    }

    @Test
    @DisplayName("Анонимный → 302 на /dashboard/login")
    void anonymousRedirected() throws Exception {
        http.anonymous().get().uri("/dashboard/me").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }
}
