package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardDatabase;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;

/**
 * POST /dashboard/api/me/settings/language — авторизация через DashboardUserDetails
 * с непустым botUserId, валидация через regex (@Pattern) + BotLanguage.fromCode (enum allow-list),
 * персист в BotUser.language через BotUserUpserter.setLanguage.
 */
@DashboardHttpTest
@DisplayName("DashboardMeSettingsController")
class DashboardMeSettingsControllerTest {

    private static final String URL = "/dashboard/api/me/settings/language";

    @RegisterExtension final DashboardHttp http = new DashboardHttp();
    @RegisterExtension final DashboardDatabase database = new DashboardDatabase();
    @Autowired private BotUserRepository botUsers;


    private static final DashboardUserDetails USER_42 = DashboardTestUsers.user("alice", 42L);
    private static final DashboardUserDetails ADMIN = DashboardTestUsers.admin();
    private static final DashboardUserDetails UNBOUND = DashboardTestUsers.unboundUser();

    @BeforeEach
    void seed() {
        botUsers.deleteAll();
        botUsers.save(BotUser.builder()
                .botUserId(42L)
                .firstSeen(Instant.now())
                .lastSeen(Instant.now())
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build());
    }

    @Test
    @DisplayName("POST с валидным кодом → 204, BotUser.language обновлён")
    void validCodePersistsLanguage() throws Exception {
        http.controllers().withCsrf(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"fa\"}").exchange()
                .expectStatus().isNoContent();

        assertThat(botUsers.findById(42L).orElseThrow().getLanguage()).isEqualTo("fa");
    }

    @Test
    @DisplayName("POST с pt-BR → 204, canonical код из enum сохраняется")
    void ptBrPersisted() throws Exception {
        http.controllers().withCsrf(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"pt-BR\"}").exchange()
                .expectStatus().isNoContent();

        assertThat(botUsers.findById(42L).orElseThrow().getLanguage()).isEqualTo("pt-BR");
    }

    @Test
    @DisplayName("POST с невалидным regex → 400")
    void invalidRegexReturns400() throws Exception {
        http.controllers().withCsrf(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"123\"}").exchange()
                .expectStatus().isBadRequest();

        assertThat(botUsers.findById(42L).orElseThrow().getLanguage()).isNull();
    }

    @Test
    @DisplayName("POST с неподдерживаемым кодом (проходит regex, но нет в enum) → 400")
    void unsupportedCodeReturns400() throws Exception {
        http.controllers().withCsrf(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"xx\"}").exchange()
                .expectStatus().isBadRequest();

        assertThat(botUsers.findById(42L).orElseThrow().getLanguage()).isNull();
    }

    @Test
    @DisplayName("POST с blank language → 400 (@NotBlank)")
    void blankLanguageReturns400() throws Exception {
        http.controllers().withCsrf(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"\"}").exchange()
                .expectStatus().isBadRequest();
    }

    @Test
    @DisplayName("POST от ADMIN (botUserId == null) → 401")
    void adminUnauthorized() throws Exception {
        http.withCsrf(ADMIN).post().uri(URL).contentType(APPLICATION_JSON).body("{\"language\":\"ru\"}")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("POST от unbound USER (botUserId == null) → 401")
    void unboundUserUnauthorized() throws Exception {
        http.controllers().withCsrf(UNBOUND).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"ru\"}").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("POST без аутентификации → redirect на login")
    void anonymousRedirects() throws Exception {
        http.withCsrf(null).post().uri(URL).contentType(APPLICATION_JSON).body("{\"language\":\"ru\"}")
                .exchange()
                .expectStatus().is3xxRedirection();
    }

    @Test
    @DisplayName("POST без CSRF-токена → 403 (Spring Security CSRF enforcement)")
    void missingCsrfReturns403() throws Exception {
        http.controllers().as(USER_42).post().uri(URL).contentType(APPLICATION_JSON)
                .body("{\"language\":\"ru\"}").exchange()
                .expectStatus().isForbidden();
    }
}
