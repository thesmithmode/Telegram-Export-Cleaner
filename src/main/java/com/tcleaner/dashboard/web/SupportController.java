package com.tcleaner.dashboard.web;

import com.tcleaner.bot.SupportMessages;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/dashboard/api/stars/users/{owner}/messages")
public class SupportController {
    private final SupportMessages messages;
    public SupportController(SupportMessages messages) {
        this.messages = messages;
    }

    public record Draft(UUID requestId, String text) {}
    public record Result(String status) {}

    private void check(DashboardUserDetails principal) {
        if (principal == null || principal.getDashboardRole() != DashboardRole.ADMIN) {
            throw new AccessDeniedException("Доступ запрещён");
        }
    }

    @GetMapping
    public ResponseEntity<List<SupportMessages.Entry>> history(@AuthenticationPrincipal DashboardUserDetails principal,
            @PathVariable long owner, @RequestParam(defaultValue = "9223372036854775807") long before) {
        check(principal);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(messages.history(owner, before));
    }

    @PostMapping
    public Result send(@AuthenticationPrincipal DashboardUserDetails principal, @PathVariable long owner,
                       @RequestBody Draft draft) {
        check(principal);
        if (draft.requestId() == null) throw new IllegalArgumentException("Нужен идентификатор сообщения");
        return new Result(messages.send(owner, draft.requestId(), draft.text(), "dashboard", null));
    }
}
