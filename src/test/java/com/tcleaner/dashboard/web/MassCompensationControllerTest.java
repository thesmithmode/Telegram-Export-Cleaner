package com.tcleaner.dashboard.web;

import java.util.List;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MassCompensationControllerTest {
    @Test void ownerIsRequiredForBothActions() {
        var service = mock(MassCompensationService.class);
        var controller = new MassCompensationController(service);
        var request = new MassCompensationService.Request("incident", 1, 2);
        var issue = new MassCompensationController.Issue(request, new MassCompensationService.Preview(List.of(), List.of()));
        assertThrows(AccessDeniedException.class, () -> controller.preview(null, request));
        assertThrows(AccessDeniedException.class, () -> controller.issue(null, issue));
        var user = new DashboardUserDetails("user", "password", List.of(), DashboardRole.USER, 1L);
        assertThrows(AccessDeniedException.class, () -> controller.preview(user, request));
        assertThrows(AccessDeniedException.class, () -> controller.issue(user, issue));
        verifyNoInteractions(service);
    }
}
