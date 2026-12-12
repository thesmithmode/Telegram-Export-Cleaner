package com.tcleaner.dashboard.auth.telegram;

import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.domain.DashboardUser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TelegramOwnerSessionTest {
    private final TelegramAuthService service = mock(TelegramAuthService.class);
    private final SecurityContextRepository contexts = mock(SecurityContextRepository.class);
    private final TelegramAuthController controller = new TelegramAuthController(service, contexts, 999L);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @ParameterizedTest
    @CsvSource({"222,ADMIN,999", "999,USER,999", "999,ADMIN,222"})
    void inconsistentLoginCannotEstablishSession(long signedId, DashboardRole role, long storedId) {
        var user = DashboardUser.builder().telegramId(storedId).role(role).username("owner").build();
        var result = new TelegramLoginService.LoginResult(user, role);
        when(service.login("data", request.getRemoteAddr(), 999L))
                .thenReturn(TelegramAuthService.LoginOutcome.ok(result, signedId));

        assertThat(controller.callback("data", request, response)).isEqualTo("redirect:/dashboard/login?error=forbidden");
        assertThat(request.getSession(false)).isNull();
        verifyNoInteractions(contexts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingContext", "emptyContext", "unauthenticated", "genericPrincipal",
            "previousOwner", "wrongRole", "wrongMarker"})
    void duplicateDoesNotRestoreIncompleteOrMismatchedSession(String scenario) {
        var session = new MockHttpSession();
        request.setSession(session);
        session.setAttribute(TelegramAuthController.class.getName() + ".telegramId",
                scenario.equals("wrongMarker") ? 222L : 999L);
        var saved = SecurityContextHolder.createEmptyContext();
        var owner = DashboardTestUsers.admin();
        Object principal = switch (scenario) {
            case "genericPrincipal" -> "admin";
            case "previousOwner" -> DashboardTestUsers.admin(222L);
            case "wrongRole" -> new DashboardUserDetails("user", "", owner.getAuthorities(),
                    DashboardRole.USER, 999L, 999L);
            default -> owner;
        };
        if (!scenario.equals("emptyContext")) {
            saved.setAuthentication(scenario.equals("unauthenticated")
                    ? UsernamePasswordAuthenticationToken.unauthenticated(principal, null)
                    : UsernamePasswordAuthenticationToken.authenticated(principal, null, owner.getAuthorities()));
        }
        if (!scenario.equals("missingContext")) {
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, saved);
        }
        when(service.login("data", request.getRemoteAddr(), 999L))
                .thenReturn(new TelegramAuthService.LoginOutcome(null, 999L, "invalid"));

        assertThat(controller.callback("data", request, response)).isEqualTo("redirect:/dashboard/login?error=invalid");
        assertThat(session.isInvalid()).isTrue();
        assertThat(request.getSession(false)).isNull();
        assertThat(response.getCookie("tg_uid").getMaxAge()).isZero();
        verifyNoInteractions(contexts);
    }
}
