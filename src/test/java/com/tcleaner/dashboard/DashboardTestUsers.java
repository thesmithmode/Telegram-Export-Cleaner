package com.tcleaner.dashboard;

import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * Фабрика тестовых {@link DashboardUserDetails} для интеграционных тестов дашборда.
 * Используется вместо {@code @WithMockUser}, т.к. последний не умеет класть
 * {@code botUserId} в principal — а RBAC-политика на нём построена.
 */
public final class DashboardTestUsers {

    private DashboardTestUsers() {
    }

    /** Админ без привязки к bot_user_id (видит всех). */
    public static DashboardUserDetails admin() {
        return admin(999L);
    }

    public static DashboardUserDetails admin(long verifiedTelegramId) {
        return new DashboardUserDetails(
                "admin", "x",
                List.of(new SimpleGrantedAuthority(DashboardRole.ADMIN.authority())),
                DashboardRole.ADMIN, null, verifiedTelegramId);
    }

    /** Рядовой USER с привязкой к конкретному bot_user_id. */
    public static DashboardUserDetails user(String username, long botUserId) {
        return new DashboardUserDetails(
                username, "x",
                List.of(new SimpleGrantedAuthority(DashboardRole.USER.authority())),
                DashboardRole.USER, botUserId);
    }

    /**
     * Exercise retained controller behavior in isolation from the transport gate.
     * Use real user(...) in dashboard access and login tests.
     */
    public static org.springframework.test.web.servlet.request.RequestPostProcessor controllerPrincipal(
            DashboardUserDetails principal) {
        // Authenticate the test owner at the transport boundary while
        // exercising the controller’s retained per-user reporting scope.
        var scoped = new DashboardUserDetails(principal.getUsername(), "", admin().getAuthorities(),
                principal.getDashboardRole(), principal.getBotUserId(), 999L);
        var authentication = org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(scoped, null, scoped.getAuthorities());
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                .authentication(authentication);
    }

    /** USER без привязки к bot_user_id — должен получать 403 на любой user-detail. */
    public static DashboardUserDetails unboundUser() {
        return new DashboardUserDetails(
                "unbound", "x",
                List.of(new SimpleGrantedAuthority(DashboardRole.USER.authority())),
                DashboardRole.USER, null);
    }
}
