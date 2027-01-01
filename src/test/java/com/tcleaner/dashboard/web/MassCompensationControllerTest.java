package com.tcleaner.dashboard.web;

import java.util.List;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class MassCompensationControllerTest {
    @TempDir Path directory;
    @Test void ownerIsRequiredForBothActions() {
        var source = new CompensationDatabase(directory);
        var db = new JdbcTemplate(source);
        var service = new MassCompensationService(db);
        var controller = new MassCompensationController(service);
        var request = new MassCompensationService.Request("incident", 1, 2);
        int before = source.connections();
        var issue = new MassCompensationController.Issue(request, new MassCompensationService.Preview(List.of(), List.of()));
        assertThrows(AccessDeniedException.class, () -> controller.preview(null, request));
        assertThrows(AccessDeniedException.class, () -> controller.issue(null, issue));
        var user = new DashboardUserDetails("user", "password", List.of(), DashboardRole.USER, 1L);
        assertThrows(AccessDeniedException.class, () -> controller.preview(user, request));
        assertThrows(AccessDeniedException.class, () -> controller.issue(user, issue));
        assertThrows(AccessDeniedException.class, () -> controller.history(user));
        assertEquals(before, source.connections());
    }
    @Test void adminCanReviewIssueAndReadHistory() {
        var source = new CompensationDatabase(directory);
        var db = new JdbcTemplate(source);
        var service = new MassCompensationService(db);
        var controller = new MassCompensationController(service);
        var admin = new DashboardUserDetails("admin", "password", List.of(), DashboardRole.ADMIN, 1L);
        long start = 1_600_000_000L;
        db.update("INSERT INTO recap_orders VALUES('paid',7,?,?,320,'paid','paid',0)", start, start + 30 * 86400);
        var request = new MassCompensationService.Request("incident", start, start + 2 * 86400);
        var preview = controller.preview(admin, request);
        assertEquals(List.of(new MassCompensationService.Award(7, null, 43)), preview.awards());
        assertTrue(preview.warnings().isEmpty());
        assertTrue(controller.history(admin).isEmpty());
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var issued = tx.execute(status -> controller.issue(admin, new MassCompensationController.Issue(request, preview)));
        assertEquals(preview, issued);
        var history = controller.history(admin);
        assertEquals(1, history.size());
        var incident = history.getFirst();
        assertTrue(incident.created() > 0);
        assertEquals(new MassCompensationService.Incident("incident", start, request.end(), "admin",
                incident.created(), 1, 43), incident);
        assertEquals(43, db.queryForObject("SELECT remaining FROM recap_grants WHERE owner=7", Integer.class));
        assertEquals(400, controller.invalid(new IllegalArgumentException("bad")).getStatusCode().value());
        assertEquals(409, controller.conflict(new IllegalStateException("changed")).getStatusCode().value());
        assertThrows(AccessDeniedException.class, () -> controller.history(null));
    }

}
