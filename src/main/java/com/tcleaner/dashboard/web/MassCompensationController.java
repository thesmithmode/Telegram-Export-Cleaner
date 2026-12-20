package com.tcleaner.dashboard.web;

import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import java.util.List;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/dashboard/api/stars/mass-compensation")
public class MassCompensationController {
    private final MassCompensationService service;
    public MassCompensationController(MassCompensationService service) { this.service = service; }
    public record Issue(MassCompensationService.Request request, MassCompensationService.Preview expected) { }
    private static void requireOwner(DashboardUserDetails principal) {
        if (principal == null || principal.getDashboardRole() != DashboardRole.ADMIN) {
            throw new AccessDeniedException("Доступ запрещён");
        }
    }
    @GetMapping("/history")
    public List<MassCompensationService.Incident> history(@AuthenticationPrincipal DashboardUserDetails principal) {
        requireOwner(principal);
        return service.history();
    }
    @PostMapping("/preview")
    public MassCompensationService.Preview preview(@AuthenticationPrincipal DashboardUserDetails principal,
                                                    @RequestBody MassCompensationService.Request request) {
        requireOwner(principal);
        return service.preview(request);
    }
    @PostMapping("/issue")
    public MassCompensationService.Preview issue(@AuthenticationPrincipal DashboardUserDetails principal,
                                                  @RequestBody Issue input) {
        requireOwner(principal);
        return service.issue(input.request(), input.expected(), principal.getUsername());
    }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> invalid(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(ex.getMessage());
    }
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<String> conflict(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
    }
}
