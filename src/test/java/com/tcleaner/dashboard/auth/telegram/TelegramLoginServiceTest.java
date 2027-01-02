package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.DashboardUserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Transactional
class TelegramLoginServiceTest {

    private static final long ADMIN_TG_ID = 999L;
    private static final long USER_TG_ID = 111L;
    private static final Instant AUTH_TIME = Instant.ofEpochSecond(1700000000L);

    @Autowired private TelegramLoginService service;
    @Autowired private BotUserRepository botUsers;
    @Autowired private DashboardUserRepository dashboardUsers;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void adminLogin_skipsBotUserUpsert_andAssignsAdminRole() {
        TelegramMiniAppLoginData data = loginData(ADMIN_TG_ID, "admin", "Admin", 1700000000L);
        TelegramLoginService.LoginResult result = service.loginOrCreate(data, ADMIN_TG_ID);

        assertThat(result.role()).isEqualTo(DashboardRole.ADMIN);
        assertThat(result.user().getRole()).isEqualTo(DashboardRole.ADMIN);
        assertThat(result.user().getBotUserId()).isNull();
        assertThat(result.user().getTelegramId()).isEqualTo(ADMIN_TG_ID);
        assertThat(result.user().getUsername()).isEqualTo("admin");
        assertThat(dashboardUsers.findByTelegramId(ADMIN_TG_ID).orElseThrow()).isSameAs(result.user());
        assertThat(botUsers.findById(ADMIN_TG_ID)).isEmpty();
    }

    @Test
    void userLogin_callsBotUserUpsert_andAssignsUserRole() {
        TelegramMiniAppLoginData data = loginData(USER_TG_ID, "alice", "Alice", 1700000000L);
        TelegramLoginService.LoginResult result = service.loginOrCreate(data, ADMIN_TG_ID);

        assertThat(result.role()).isEqualTo(DashboardRole.USER);
        assertThat(result.user().getRole()).isEqualTo(DashboardRole.USER);
        assertThat(result.user().getBotUserId()).isEqualTo(USER_TG_ID);
        assertThat(result.user().getTelegramId()).isEqualTo(USER_TG_ID);
        assertThat(result.user().getUsername()).isEqualTo("alice");
        assertThat(dashboardUsers.findByTelegramId(USER_TG_ID).orElseThrow()).isSameAs(result.user());
        assertProfile("alice", "Alice");
    }

    @Test
    void miniAppPreservesFullTelegramNameInBotProfile() {
        var data = new TelegramMiniAppLoginData(Map.of("auth_date", "1700000000"),
                Map.of("id", USER_TG_ID, "username", "alice", "first_name", "Alice", "last_name", "Smith"));
        service.loginOrCreate(data, ADMIN_TG_ID);
        assertProfile("alice", "Alice Smith");
        var account = dashboardUsers.findByTelegramId(USER_TG_ID).orElseThrow();
        assertThat(account.getUsername()).isEqualTo("alice");
        assertThat(account.getRole()).isEqualTo(DashboardRole.USER);
        assertThat(account.getBotUserId()).isEqualTo(USER_TG_ID);
    }

    @Test
    void miniAppWithoutUsernameRecordsCompleteProfile() {
        botUsers.saveAndFlush(BotUser.builder().botUserId(USER_TG_ID).username("old")
                .firstSeen(AUTH_TIME.minusSeconds(1)).lastSeen(AUTH_TIME.minusSeconds(1))
                .profileSeenAt(AUTH_TIME.minusSeconds(1)).build());
        var data = new TelegramMiniAppLoginData(Map.of("auth_date", "1700000000"),
                Map.of("id", USER_TG_ID, "first_name", "Alice"));
        service.loginOrCreate(data, ADMIN_TG_ID);
        assertProfile(null, "Alice");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void userLogin_propagatesUpsertException_andSkipsFindOrCreate() {
        TelegramMiniAppLoginData data = loginData(USER_TG_ID, "bob", "Bob", 1700000000L);
        jdbc.execute("CREATE TRIGGER login_test_fail_upsert BEFORE INSERT ON bot_users "
                + "WHEN NEW.bot_user_id = 111 BEGIN SELECT RAISE(ABORT, 'DB down'); END");
        try {
            assertThatThrownBy(() -> service.loginOrCreate(data, ADMIN_TG_ID))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("DB down");
            assertThat(dashboardUsers.findByTelegramId(USER_TG_ID)).isEmpty();
            assertThat(botUsers.findById(USER_TG_ID)).isEmpty();
        } finally {
            jdbc.execute("DROP TRIGGER login_test_fail_upsert");
        }
    }

    private void assertProfile(String username, String displayName) {
        entityManager.flush();
        entityManager.clear();
        BotUser profile = botUsers.findById(USER_TG_ID).orElseThrow();
        assertThat(profile.getUsername()).isEqualTo(username);
        assertThat(profile.getDisplayName()).isEqualTo(displayName);
        assertThat(profile.getProfileSeenAt()).isEqualTo(AUTH_TIME);
        assertThat(profile.getDisplayNameSeenAt()).isEqualTo(AUTH_TIME);
        assertThat(profile.getLastSeen()).isEqualTo(AUTH_TIME);
    }

    private static TelegramMiniAppLoginData loginData(long id, String username, String firstName, long authDate) {
        Map<String, String> params = Map.of("auth_date", Long.toString(authDate));
        Map<String, Object> user = Map.of("id", id, "username", username, "first_name", firstName);
        return new TelegramMiniAppLoginData(params, user);
    }
}
