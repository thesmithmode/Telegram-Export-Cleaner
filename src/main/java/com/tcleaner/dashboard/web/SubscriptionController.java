package com.tcleaner.dashboard.web;

import com.tcleaner.bot.ChatEligibilityService;
import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.DashboardRole;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.dto.CreateSubscriptionRequest;
import com.tcleaner.dashboard.dto.SubscriptionDto;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.security.BotUserAccessPolicy;
import com.tcleaner.dashboard.service.ingestion.ChatUpserter;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import jakarta.validation.Valid;
import com.tcleaner.dashboard.util.PaginationUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@RestController
@RequestMapping("/dashboard/api/subscriptions")
public class SubscriptionController {

    private static final int ADMIN_LIST_PAGE_SIZE = 500;

    private final SubscriptionService subscriptionService;
    private final ChatSubscriptionRepository subscriptionRepository;
    private final ChatUpserter chatUpserter;
    private final ChatRepository chatRepository;
    private final BotUserRepository botUserRepository;
    private final BotUserAccessPolicy accessPolicy;
    private final ChatEligibilityService eligibility;

    public SubscriptionController(SubscriptionService subscriptionService,
                                  ChatSubscriptionRepository subscriptionRepository,
                                  ChatUpserter chatUpserter,
                                  ChatRepository chatRepository,
                                  BotUserRepository botUserRepository,
                                  BotUserAccessPolicy accessPolicy,
                                  ChatEligibilityService eligibility) {
        this.subscriptionService = subscriptionService;
        this.subscriptionRepository = subscriptionRepository;
        this.chatUpserter = chatUpserter;
        this.chatRepository = chatRepository;
        this.botUserRepository = botUserRepository;
        this.accessPolicy = accessPolicy;
        this.eligibility = eligibility;
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(SubscriptionService.ScheduleLimitReached.class)
    public ResponseEntity<Map<String, String>> limitReached() {
        return ResponseEntity.status(CONFLICT).body(Map.of("code", "SCHEDULE_LIMIT"));
    }

    public record SubscriptionPage(List<SubscriptionDto> content, int number, int totalPages, long totalElements, Long activeCount, Integer scheduleLimit, Boolean scheduleUnlimited, Map<String, Long> counts) {}

    @GetMapping(params = "page")
    public SubscriptionPage listPage(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @RequestParam int page,
            @RequestParam(defaultValue = "100") int size,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String status) {
        if (principal.getDashboardRole() != DashboardRole.ADMIN) {
            requireBoundUser(principal);
            userId = principal.getBotUserId();
        }
        int pageSize = PaginationUtils.clamp(size, ADMIN_LIST_PAGE_SIZE);
        if (page < 0 || (long) page * pageSize > Integer.MAX_VALUE) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid subscription page");
        }
        var request = PageRequest.of(page, pageSize, Sort.by(Sort.Direction.DESC, "id"));
        SubscriptionStatus filter = null;
        if (status != null && !status.equals("ALL")) {
            try { filter = SubscriptionStatus.valueOf(status); }
            catch (IllegalArgumentException e) { throw new ResponseStatusException(BAD_REQUEST, "Invalid subscription status"); }
        }
        var result = filter == null ? (userId == null ? subscriptionService.listAll(request)
                : subscriptionService.listForUser(userId, request))
                : (userId == null ? subscriptionRepository.findAllByStatus(filter, request)
                : subscriptionRepository.findAllByBotUserIdAndStatus(userId, filter, request));
        Map<String, Long> counts = null;
        if (status != null) {
            long active = count(userId, SubscriptionStatus.ACTIVE);
            long paused = count(userId, SubscriptionStatus.PAUSED);
            long archived = count(userId, SubscriptionStatus.ARCHIVED);
            counts = Map.of("ALL", active + paused + archived, "ACTIVE", active, "PAUSED", paused, "ARCHIVED", archived);
        }
        var allowance = userId == null ? null : subscriptionService.scheduleAllowance(userId);
        return new SubscriptionPage(toDtoList(result.getContent()), result.getNumber(),
                result.getTotalPages(), result.getTotalElements(),
                userId == null ? null : (counts == null ? subscriptionService.activeCount(userId) : counts.get("ACTIVE")),
                allowance == null || allowance.unlimited() ? null : allowance.limit().orElseThrow(),
                allowance == null ? null : allowance.unlimited(), counts);
    }

    private long count(Long userId, SubscriptionStatus status) {
        return userId == null ? subscriptionRepository.countByStatus(status)
                : subscriptionRepository.countByBotUserIdAndStatus(userId, status);
    }

    @GetMapping(params = "!page")
    public List<SubscriptionDto> list(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @RequestParam(required = false) Long userId) {
        List<ChatSubscription> subs;
        if (principal.getDashboardRole() == DashboardRole.ADMIN) {
            if (userId != null) {
                subs = subscriptionService.listForUser(userId);
            } else {
                Page<ChatSubscription> page = subscriptionService.listAll(
                        PageRequest.of(0, ADMIN_LIST_PAGE_SIZE, Sort.by(Sort.Direction.DESC, "id")));
                subs = page.getContent();
            }
        } else {
            requireBoundUser(principal);
            subs = subscriptionService.listForUser(principal.getBotUserId());
        }
        return toDtoList(subs);
    }

    @GetMapping("/{id}")
    public SubscriptionDto get(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @PathVariable Long id) {
        ChatSubscription sub = subscriptionService.findById(id)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Subscription not found"));
        if (!accessPolicy.canSeeUser(
                principal.getDashboardRole(), principal.getBotUserId(), sub.getBotUserId())) {
            // 404 вместо 403 — не раскрываем факт существования чужой подписки (IDOR)
            throw new ResponseStatusException(NOT_FOUND, "Subscription not found");
        }
        String display = chatRepository.findById(sub.getChatRefId())
                .map(this::formatChatDisplay)
                .orElse(String.valueOf(sub.getChatRefId()));
        return SubscriptionDto.fromEntity(sub, display);
    }

    // botUserId берётся из principal — USER не может создать подписку за другого; ADMIN не создаёт вообще.
    @PostMapping
    public ResponseEntity<SubscriptionDto> create(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @Valid @RequestBody CreateSubscriptionRequest request) {
        if (principal.getDashboardRole() == DashboardRole.ADMIN) {
            throw new AccessDeniedException("ADMIN cannot create subscriptions on behalf of users");
        }
        if (principal.getBotUserId() == null) {
            throw new ResponseStatusException(UNAUTHORIZED, "Account not bound to a Telegram user");
        }

        var target = eligibility.check(request.chatIdentifier());
        if (!target.eligible()) {
            throw new ResponseStatusException(BAD_REQUEST,
                    "Invalid chat identifier: use a public @username or t.me link");
        }

        Chat chat = chatUpserter.upsert(target.canonicalIdentifier(), target.displayName(),
                target.topicId(), null, Instant.now());

        ChatSubscription created;
        try {
            created = subscriptionService.create(
                    principal.getBotUserId(),
                    chat.getId(),
                    request.periodHours(),
                    request.desiredTimeMsk(),
                    request.sinceDate());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(BAD_REQUEST, e.getMessage());
        } catch (SubscriptionService.ScheduleLimitReached e) {
            throw e;
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(CONFLICT, e.getMessage());
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw new ResponseStatusException(CONFLICT, "Subscription conflict");
        }
        String display = formatChatDisplay(chat);
        SubscriptionDto dto = SubscriptionDto.fromEntity(created, display);
        return ResponseEntity
                .created(URI.create("/dashboard/api/subscriptions/" + created.getId()))
                .body(dto);
    }

    @PatchMapping("/{id}/pause")
    public SubscriptionDto pause(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @PathVariable Long id) {
        ChatSubscription sub = requireVisible(principal, id);
        try {
            ChatSubscription paused = subscriptionService.pause(sub.getId());
            return SubscriptionDto.fromEntity(paused, getChatDisplay(paused.getChatRefId()));
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(CONFLICT, e.getMessage());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(NOT_FOUND, e.getMessage());
        }
    }

    @PatchMapping("/{id}/resume")
    public SubscriptionDto resume(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @PathVariable Long id) {
        ChatSubscription sub = requireVisible(principal, id);
        try {
            ChatSubscription resumed = subscriptionService.resume(sub.getId());
            return SubscriptionDto.fromEntity(resumed, getChatDisplay(resumed.getChatRefId()));
        } catch (SubscriptionService.ScheduleLimitReached e) {
            throw e;
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(CONFLICT, e.getMessage());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(NOT_FOUND, e.getMessage());
        }
    }

    public record RestoreRequest(String version) {}

    @PatchMapping("/{id}/restore")
    public SubscriptionDto restore(@AuthenticationPrincipal DashboardUserDetails principal,
                                   @PathVariable Long id, @RequestBody RestoreRequest request) {
        ChatSubscription sub = requireVisible(principal, id);
        final long version;
        try { version = Long.parseLong(request.version()); }
        catch (NumberFormatException | NullPointerException e) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid version");
        }
        try {
            ChatSubscription restored = subscriptionService.restore(id, sub.getBotUserId(), version);
            return SubscriptionDto.fromEntity(restored, getChatDisplay(restored.getChatRefId()));
        } catch (SubscriptionService.ScheduleLimitReached e) {
            throw e;
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(CONFLICT, e.getMessage());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(NOT_FOUND, e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(
            @AuthenticationPrincipal DashboardUserDetails principal,
            @PathVariable Long id) {
        ChatSubscription sub = requireVisible(principal, id);
        try {
            subscriptionService.delete(sub.getId());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(NOT_FOUND, e.getMessage());
        }
        return ResponseEntity.noContent().build();
    }

    private ChatSubscription requireVisible(DashboardUserDetails principal, Long id) {
        ChatSubscription sub = subscriptionService.findById(id)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Subscription not found"));
        if (!accessPolicy.canSeeUser(
                principal.getDashboardRole(), principal.getBotUserId(), sub.getBotUserId())) {
            // 404 вместо 403 — не раскрываем факт существования чужой подписки (IDOR)
            throw new ResponseStatusException(NOT_FOUND, "Subscription not found");
        }
        return sub;
    }

    private void requireBoundUser(DashboardUserDetails principal) {
        if (principal.getDashboardRole() != DashboardRole.ADMIN
                && principal.getBotUserId() == null) {
            throw new ResponseStatusException(UNAUTHORIZED, "Account not bound to a Telegram user");
        }
    }

    private List<SubscriptionDto> toDtoList(List<ChatSubscription> subs) {
        if (subs.isEmpty()) {
            return List.of();
        }
        Set<Long> chatIds = subs.stream()
                .map(ChatSubscription::getChatRefId)
                .collect(Collectors.toSet());
        Map<Long, String> chatMap = chatRepository.findAllById(chatIds).stream()
                .collect(Collectors.toMap(Chat::getId, this::formatChatDisplay));

        Set<Long> userIds = subs.stream()
                .map(ChatSubscription::getBotUserId)
                .collect(Collectors.toSet());
        Map<Long, String> userMap = botUserRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(BotUser::getBotUserId, this::formatUserDisplay));

        return subs.stream()
                .map(s -> SubscriptionDto.fromEntity(s,
                        chatMap.getOrDefault(s.getChatRefId(), String.valueOf(s.getChatRefId())),
                        userMap.get(s.getBotUserId())))
                .toList();
    }

    private String getChatDisplay(long chatRefId) {
        return chatRepository.findById(chatRefId)
                .map(this::formatChatDisplay)
                .orElse(String.valueOf(chatRefId));
    }

    private String formatChatDisplay(Chat chat) {
        String name = ChatEligibilityService.storedDisplayName(
                chat.getCanonicalChatId(), chat.getChatIdRaw(), chat.getTopicId());
        return chat.getChatTitle() == null || chat.getChatTitle().isBlank()
                ? name : chat.getChatTitle() + " (" + name + ")";
    }

    private String formatUserDisplay(BotUser user) {
        if (user.getUsername() != null) return "@" + user.getUsername();
        if (user.getDisplayName() != null) return user.getDisplayName();
        return String.valueOf(user.getBotUserId());
    }
}
