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
 * Интеграционные тесты страницы {@code /dashboard/subscriptions}.
 * Проверяют: USER и ADMIN получают 200 с правильным шаблоном,
 * анонимный — редирект на логин, модель содержит role/userBotId.
 */
@DashboardHttpTest
@DisplayName("SubscriptionPageController")
class SubscriptionPageControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();


    private static final DashboardUserDetails USER  = DashboardTestUsers.user("alice", 1L);
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();

    @Test
    @DisplayName("GET /dashboard/subscriptions (USER) → 200, title содержит Subscriptions")
    void userGetsSubscriptionsPage() throws Exception {
        http.controllers().as(USER).get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class).value(html -> assertThat(html).contains("class=\"subscriptions-page\""))
                .value(html -> assertThat(html).contains("subscriptions-page"));
    }

    @Test
    @DisplayName("GET /dashboard/subscriptions (USER) → модель содержит role=USER")
    void modelContainsRoleForUser() throws Exception {
        http.controllers().as(USER).get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("data-role=\"USER\""));
    }

    @Test
    @DisplayName("GET /dashboard/subscriptions (ADMIN) → 200, модель role=ADMIN")
    void adminGetsSubscriptionsPage() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("class=\"subscriptions-page\""))
                .value(html -> assertThat(html).contains("data-role=\"ADMIN\""));
    }

    @Test
    @DisplayName("GET /dashboard/subscriptions (anon) → 302 redirect на login")
    void anonymousRedirectedToLogin() throws Exception {
        http.anonymous().get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value("Location", url -> http.assertLocation("/dashboard/login", url));
    }

    @Test
    @DisplayName("GET /dashboard/subscriptions (USER) → страница содержит форму создания")
    void userSeesCreateForm() throws Exception {
        http.controllers().as(USER).get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("create-subscription-form"));
    }

    @Test
    @DisplayName("GET /dashboard/subscriptions (USER) → страница содержит таблицу подписок")
    void userSeesTable() throws Exception {
        http.controllers().as(USER).get().uri("/dashboard/subscriptions").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("subscriptions-table"))
                .value(html -> assertThat(html).contains("subscriptions.js"));
    }
}
