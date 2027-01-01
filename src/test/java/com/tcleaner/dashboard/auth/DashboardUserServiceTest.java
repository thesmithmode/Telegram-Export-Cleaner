package com.tcleaner.dashboard.auth;

import com.tcleaner.dashboard.domain.AuthProvider;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.domain.DashboardUser;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.DashboardUserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class DashboardUserServiceTest {

    @Autowired private DashboardUserRepository repo;
    @Autowired private BotUserRepository botUsers;
    @Autowired private DashboardUserService service;
    @Autowired private EntityManager entityManager;

    @BeforeEach
    void createBotUsers() {
        Instant now = Instant.now();
        botUsers.saveAndFlush(BotUser.builder().botUserId(111L).firstSeen(now).lastSeen(now).build());
        botUsers.saveAndFlush(BotUser.builder().botUserId(777L).firstSeen(now).lastSeen(now).build());
    }

    @Test
    void createsNewUserWhenMissing() {
        DashboardUser user = service.findOrCreate(111L, "John", "johnny", DashboardRole.USER, 111L);

        assertThat(user.getTelegramId()).isEqualTo(111L);
        assertThat(user.getUsername()).isEqualTo("johnny");
        assertThat(user.getRole()).isEqualTo(DashboardRole.USER);
        assertThat(user.getBotUserId()).isEqualTo(111L);
        assertThat(user.getProvider()).isEqualTo(AuthProvider.TELEGRAM);
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getPasswordHash()).isEmpty();
        entityManager.flush();
        entityManager.clear();
        assertThat(repo.findByTelegramId(111L)).isPresent();
    }

    @Test
    void updatesExistingUsernameAndLastLogin() {
        DashboardUser existing = DashboardUser.builder()
                .telegramId(111L).username("old_name").passwordHash("")
                .role(DashboardRole.USER).botUserId(111L)
                .provider(AuthProvider.TELEGRAM)
                .createdAt(Instant.parse("2026-01-01T00:00:00Z"))
                .enabled(true).build();
        existing = repo.saveAndFlush(existing);
        Long existingId = existing.getId();
        entityManager.clear();

        DashboardUser result = service.findOrCreate(111L, "John", "new_name", DashboardRole.USER, 111L);

        assertThat(result.getUsername()).isEqualTo("new_name");
        assertThat(result.getLastLoginAt()).isNotNull();
        entityManager.flush();
        entityManager.clear();
        DashboardUser saved = repo.findById(existingId).orElseThrow();
        assertThat(saved.getUsername()).isEqualTo("new_name");
        assertThat(saved.getLastLoginAt()).isNotNull();
    }

    @Test
    void usernameFallsBackToFirstNamePlusTelegramIdWhenUsernameIsNull() {
        // firstName глобально не уникален → добавляем _telegramId суффикс
        // чтобы избежать UNIQUE-коллизии на username-столбце.
        DashboardUser user = service.findOrCreate(999L, "Admin", null, DashboardRole.ADMIN, null);

        assertThat(user.getUsername()).isEqualTo("Admin_999");
    }

    @Test
    void usernameFallsBackToTgIdWhenBothNull() {
        DashboardUser user = service.findOrCreate(777L, null, null, DashboardRole.USER, 777L);

        assertThat(user.getUsername()).isEqualTo("tg_777");
    }

    @Test
    void whitespaceCannotBecomeADashboardUsername() {
        assertThat(service.findOrCreate(42L, " ", " ", DashboardRole.ADMIN, null).getUsername()).isEqualTo("tg_42");
    }
}
