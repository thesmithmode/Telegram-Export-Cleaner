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
import org.springframework.test.context.TestPropertySource;


@DashboardHttpTest
@TestPropertySource(properties = "dashboard.donate.ton=EQCtest-ton-address-1234567890")
@DisplayName("DashboardAboutPageController")
class DashboardAboutPageControllerTest {

    private static final DashboardUserDetails USER_42 = DashboardTestUsers.user("alice", 42L);
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();

    @RegisterExtension final DashboardHttp http = new DashboardHttp();

    @Test
    @DisplayName("USER GET /dashboard/about → 403")
    void userCannotReachPage() throws Exception {
        http.as(USER_42).get().uri("/dashboard/about").exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("ADMIN тоже может открыть /dashboard/about (для просмотра TON)")
    void adminGetsPage() throws Exception {
        http.as(ADMIN).get().uri("/dashboard/about").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("class=\"about-page\""))
                .value(html -> assertThat(html).contains("data-donate-ton=\"EQCtest-ton-address-1234567890\""));
    }

    @Test
    @DisplayName("анонимный → redirect на /dashboard/login")
    void anonymousRedirects() throws Exception {
        http.anonymous().get().uri("/dashboard/about").exchange()
                .expectStatus().is3xxRedirection();
    }
}
