package com.tcleaner.dashboard.auth;

import com.tcleaner.dashboard.domain.DashboardRole;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;

import java.util.Collection;

/**
 * Расширяет стандартный {@link User}: добавляет {@link DashboardRole}
 * и {@code botUserId} — нужны API-контроллеру для вызова {@code BotUserAccessPolicy}.
 */
public class DashboardUserDetails extends User {

    private final DashboardRole dashboardRole;
    private final Long botUserId;
    // The verified Telegram identity is separate from the optional reporting
    // scope (botUserId). An administrator has no per-user reporting scope.
    private final Long verifiedTelegramId;

    public DashboardUserDetails(String username, String password,
                                Collection<? extends GrantedAuthority> authorities,
                                DashboardRole dashboardRole, Long botUserId) {
        this(username, password, authorities, dashboardRole, botUserId, null);
    }

    public DashboardUserDetails(String username, String password,
                                Collection<? extends GrantedAuthority> authorities,
                                DashboardRole dashboardRole, Long botUserId, Long verifiedTelegramId) {
        super(username, password, authorities);
        this.dashboardRole = dashboardRole;
        this.botUserId = botUserId;
        this.verifiedTelegramId = verifiedTelegramId;
    }

    public boolean verifiedFor(long owner) {
        return owner > 0 && Long.valueOf(owner).equals(verifiedTelegramId);
    }

    public DashboardRole getDashboardRole() {
        return dashboardRole;
    }

    public Long getBotUserId() {
        return botUserId;
    }
}
