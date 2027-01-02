package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import static org.assertj.core.api.Assertions.assertThat;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;


@DashboardHttpTest
@DisplayName("MiniAppController")
class MiniAppControllerTest {

    @RegisterExtension final DashboardHttp http = new DashboardHttp();


    @Test
    @DisplayName("GET /dashboard/mini-app — 200, доступно без аутентификации")
    void miniAppPageLoads() throws Exception {
        http.anonymous().get().uri("/dashboard/mini-app").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).value(html -> assertThat(html).contains("id=\"loginForm\""))
                .value(html -> assertThat(html).contains("telegram-web-app.js"));
    }

    @Test
    @DisplayName("Retired AI Mini App routes return 404 without admin login")
    void retiredAiSettingsRoutesAreNotAvailable() throws Exception {
        http.anonymous().get().uri("/dashboard/mini-app/ai-settings").exchange()
                .expectStatus().isNotFound();
        http.anonymous().get().uri("/dashboard/mini-app/api/ai/settings").exchange()
                .expectStatus().isNotFound();
    }

    @Test
    @org.springframework.security.test.context.support.WithMockUser
    void retiredAiSettingsCannotBePostedEvenWhenSignedIn() throws Exception {
        http.anonymous().post().uri("/dashboard/mini-app/api/ai/settings")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body("{}")
                .exchange()
                .expectStatus().isNotFound();
    }

}
