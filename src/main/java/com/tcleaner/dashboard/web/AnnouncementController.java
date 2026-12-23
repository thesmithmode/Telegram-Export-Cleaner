package com.tcleaner.dashboard.web;

import com.tcleaner.bot.Announcements;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import java.util.List;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/dashboard/api/announcements")
public class AnnouncementController {
    private final Announcements announcements;
    public AnnouncementController(Announcements announcements) { this.announcements = announcements; }
    public record Draft(String text) {}

    private void check(DashboardUserDetails user) {
        if (user == null || user.getDashboardRole() != DashboardRole.ADMIN)
            throw new AccessDeniedException("Доступ запрещён");
    }

    @PostMapping("/preview")
    public Announcements.Preview preview(@AuthenticationPrincipal DashboardUserDetails user, @RequestBody Draft draft) {
        check(user);
        return announcements.preview(draft.text());
    }

    @PostMapping("/{id}/start")
    public void start(@AuthenticationPrincipal DashboardUserDetails user, @PathVariable UUID id) {
        check(user);
        announcements.start(id);
    }

    @PostMapping("/{id}/cancel")
    public void cancel(@AuthenticationPrincipal DashboardUserDetails user, @PathVariable UUID id) {
        check(user);
        announcements.cancel(id);
    }

    @GetMapping
    public List<Announcements.Report> history(@AuthenticationPrincipal DashboardUserDetails user) {
        check(user);
        return announcements.history();
    }
}
