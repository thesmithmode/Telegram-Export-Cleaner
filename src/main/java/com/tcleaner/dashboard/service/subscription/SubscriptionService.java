package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Service
public class SubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);

    static final Duration CONFIRMATION_WINDOW = Duration.ofHours(48);

    private static final Pattern TIME_PATTERN = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final Set<Integer> ALLOWED_PERIODS = Set.of(24, 48, 72, 168);

    private final ChatSubscriptionRepository repository;

    public SubscriptionService(ChatSubscriptionRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public ChatSubscription create(long botUserId, long chatRefId, int periodHours,
                                   String desiredTimeMsk, Instant sinceDate) {
        return create(botUserId, chatRefId, periodHours, desiredTimeMsk, sinceDate, false);
    }

    @Transactional
    public ChatSubscription create(long botUserId, long chatRefId, int periodHours,
                                   String desiredTimeMsk, Instant sinceDate, boolean preserveLinks) {
        return createInternal(botUserId, chatRefId, periodHours, desiredTimeMsk, sinceDate, preserveLinks);
    }

    /** Retain the review API while leaving paused schedules unchanged. */
    @Transactional
    public ChatSubscription createReviewed(long botUserId, long chatRefId, int periodHours,
                                           String desiredTimeMsk, boolean preserveLinks, Long expectedPausedId) {
        return createInternal(botUserId, chatRefId, periodHours, desiredTimeMsk, null, preserveLinks);
    }

    private ChatSubscription createInternal(long botUserId, long chatRefId, int periodHours,
                                            String desiredTimeMsk, Instant sinceDate, boolean preserveLinks) {
        validateSchedule(periodHours, desiredTimeMsk);
        Instant now = Instant.now();
        if (sinceDate == null) {
            sinceDate = now;
        }
        if (sinceDate.isAfter(now)) {
            throw new IllegalArgumentException("since_date must not be in the future");
        }
        if (sinceDate.isBefore(now.minusSeconds((long) periodHours * 3600L))) {
            throw new IllegalArgumentException("since_date cannot be earlier than period window");
        }
        repository.reserveWriter();
        requireAvailableSlot(botUserId);

        ChatSubscription subscription = ChatSubscription.builder()
                .botUserId(botUserId)
                .chatRefId(chatRefId)
                .periodHours(periodHours)
                .desiredTimeMsk(desiredTimeMsk)
                .sinceDate(sinceDate)
                .preserveLinks(preserveLinks)
                .status(SubscriptionStatus.ACTIVE)
                .consecutiveFailures(0)
                .lastConfirmAt(now)
                .confirmSentAt(null)
                .lastRunAt(null)
                .lastSuccessAt(null)
                .lastFailureAt(null)
                .createdAt(now)
                .updatedAt(now)
                .build();

        ChatSubscription saved = repository.save(subscription);
        log.info("Subscription created: id={} botUserId={} chatRefId={} period={}",
                saved.getId(), botUserId, chatRefId, periodHours);
        return saved;
    }

    @Transactional(readOnly = true)
    public ScheduleAllowance scheduleAllowance(long owner) {
        return repository.hasGodMode(owner) ? ScheduleAllowance.unbounded()
                : ScheduleAllowance.limited(repository.scheduleLimit(owner));
    }

    @Transactional(readOnly = true)
    public long activeCount(long owner) {
        return repository.countByBotUserIdAndStatus(owner, SubscriptionStatus.ACTIVE);
    }

    public static final class ScheduleLimitReached extends IllegalStateException {
        public ScheduleLimitReached() {
            super("SCHEDULE_LIMIT");
        }
    }

    // The caller reserves the SQLite writer before checking the allowance and changing rows.
    private void requireAvailableSlot(long owner) {
        var allowance = scheduleAllowance(owner);
        if (!allowance.unlimited() && !allowance.canAdd(activeCount(owner))) {
            throw new ScheduleLimitReached();
        }
    }

    /** Pause the newest excess schedules after a paid period ends or is refunded. */
    @Transactional
    public void reconcileScheduleLimits() {
        repository.reserveWriter();
        repository.ownersWithMultipleSchedules().forEach(this::reconcileOwner);
        // A late renewal may arrive after all but one schedule were paused.
        var slots = new java.util.HashMap<Long, Long>();
        for (var row : repository.renewedSchedules()) {
            long owner = row.getBotUserId();
            var allowance = scheduleAllowance(owner);
            long available = allowance.unlimited() ? 0
                    : slots.computeIfAbsent(owner, id -> (long) allowance.limit().getAsInt() - activeCount(id));
            if (allowance.unlimited() || available > 0) {
                activate(row);
                if (!allowance.unlimited()) slots.put(owner, available - 1);
            } else {
                // A newly chosen schedule has priority, even if a slot opens much later.
                row.setLimitPauseOrder(null);
            }
        }
    }

    private void reconcileOwner(Long owner, List<ChatSubscription> active, int limit, String expired) {
        if (active.size() <= limit) {
            return;
        }
        var ordered = active.stream().sorted(java.util.Comparator
                .comparing(ChatSubscription::getCreatedAt)
                .thenComparing(ChatSubscription::getId)).toList();
        Instant now = Instant.now();
        for (int i = Math.max(0, limit); i < ordered.size(); i++) {
            var subscription = ordered.get(i);
            subscription.setStatus(SubscriptionStatus.PAUSED);
            subscription.setLimitPauseOrder(expired);
            subscription.setDispatchPending(false);
            subscription.setDispatchRevoked(subscription.getLastRunAt() != null);
            subscription.setUpdatedAt(now);
            repository.save(subscription);
        }
    }

    private void reconcileOwner(long owner) {
        var allowance = scheduleAllowance(owner);
        if (allowance.unlimited()) return;
        int limit = allowance.limit().getAsInt();
        if (activeCount(owner) <= limit) return;
        reconcileOwner(owner, repository.findAllByBotUserIdAndStatus(owner, SubscriptionStatus.ACTIVE),
                limit, repository.expiredRenewableOrder(owner));
    }

    /** Called in the transaction that removes God mode. Ignore stale revocation calls. */
    @Transactional
    public void reconcileAfterGodRevocation(long owner) {
        repository.reserveWriter();
        var allowance = scheduleAllowance(owner);
        if (allowance.unlimited()) return;
        int limit = allowance.limit().getAsInt();
        if (activeCount(owner) <= limit) return;
        reconcileOwner(owner, repository.findAllByBotUserIdAndStatus(owner, SubscriptionStatus.ACTIVE), limit, null);
    }

    /** Recheck a pending dispatch against the current allowance before sending it. */
    @Transactional
    public boolean mayDispatchPending(long id, long expectedVersion) {
        repository.reserveWriter();
        var subscription = repository.findById(id).orElse(null);
        if (subscription == null) {
            return false;
        }
        reconcileOwner(subscription.getBotUserId());
        return subscription.getStatus() == SubscriptionStatus.ACTIVE
                && subscription.isDispatchPending() && subscription.getVersion() == expectedVersion;
    }

    @Transactional(readOnly = true)
    public Optional<ChatSubscription> findOwned(long botUserId, long id) {
        return repository.findById(id).filter(subscription -> subscription.getBotUserId() == botUserId);
    }

    @Transactional
    public ChatSubscription updateSchedule(long botUserId, long id, int periodHours, String desiredTimeMsk) {
        repository.reserveWriter();
        ChatSubscription subscription = findOwned(botUserId, id)
                .filter(row -> row.getStatus() != SubscriptionStatus.ARCHIVED)
                .orElseThrow();
        validateSchedule(periodHours, desiredTimeMsk);
        subscription.setPeriodHours(periodHours);
        subscription.setDesiredTimeMsk(desiredTimeMsk);
        if (subscription.getRestoreRunAt() != null) {
            subscription.setRestoreRunAt(SubscriptionScheduler.nextRestoreSlot(subscription, Instant.now()));
        }
        subscription.setUpdatedAt(Instant.now());
        return repository.save(subscription);
    }

    @Transactional
    public ChatSubscription updateLinks(long botUserId, long id, boolean preserveLinks) {
        repository.reserveWriter();
        ChatSubscription subscription = findOwned(botUserId, id)
                .filter(row -> row.getStatus() != SubscriptionStatus.ARCHIVED)
                .orElseThrow();
        subscription.setPreserveLinks(preserveLinks);
        return repository.save(subscription);
    }

    private static void validateSchedule(int periodHours, String desiredTimeMsk) {
        if (!ALLOWED_PERIODS.contains(periodHours)) {
            throw new IllegalArgumentException("period_hours must be 24/48/72/168");
        }
        if (desiredTimeMsk == null || !TIME_PATTERN.matcher(desiredTimeMsk).matches()) {
            throw new IllegalArgumentException("desired_time_msk must be HH:MM");
        }
    }

    @Transactional
    public ChatSubscription pause(long id) {
        return mutate(id, s -> {
            if (s.getStatus() == SubscriptionStatus.ARCHIVED) {
                throw new IllegalStateException("archived subscription cannot be paused");
            }
            s.setDispatchPending(false);
            s.setLimitPauseOrder(null);
            s.setStatus(SubscriptionStatus.PAUSED);
        });
    }

    // Idempotent: если уже ACTIVE — no-op. ARCHIVED не резюмировать.
    @Transactional
    public ChatSubscription resume(long id) {
        ChatSubscription subscription = findExistingById(id);
        if (subscription.getStatus() == SubscriptionStatus.ARCHIVED) {
            throw new IllegalStateException("archived subscription cannot be resumed");
        }
        if (subscription.getStatus() == SubscriptionStatus.ACTIVE) {
            return subscription;
        }
        requireAvailableSlot(subscription.getBotUserId());
        return activate(subscription);
    }

    /** Only an explicit action on this archived revision can restore it. */
    @Transactional
    public ChatSubscription restore(long id, long owner, long expectedVersion) {
        ChatSubscription subscription = findExistingById(id);
        if (subscription.getBotUserId() != owner) {
            throw new NoSuchElementException("ChatSubscription not found");
        }
        if (subscription.getStatus() != SubscriptionStatus.ARCHIVED
                || subscription.getVersion() != expectedVersion) {
            throw new IllegalStateException("Archived schedule changed");
        }
        requireAvailableSlot(owner);
        subscription.setDispatchPending(false);
        subscription.setConsecutiveFailures(0);
        return activate(subscription);
    }

    private ChatSubscription activate(ChatSubscription subscription) {
        subscription.setLimitPauseOrder(null);
        Instant now = Instant.now();
        if (subscription.getStatus() == SubscriptionStatus.ARCHIVED || subscription.getRestoreRunAt() != null) {
            subscription.setRestoreRunAt(SubscriptionScheduler.nextRestoreSlot(subscription, now));
        }
        subscription.setStatus(SubscriptionStatus.ACTIVE);
        subscription.setDispatchRevoked(subscription.getLastRunAt() != null);
        subscription.setConfirmSentAt(null);
        subscription.setConfirmReminderAt(null);
        subscription.setConfirmToken(null);
        subscription.setLastConfirmAt(now);
        subscription.setUpdatedAt(now);
        return repository.save(subscription);
    }

    @Transactional
    public void delete(long id) {
        findExistingById(id);
        repository.deleteById(id);
    }

    @Transactional
    public ChatSubscription archive(long id) {
        ChatSubscription saved = mutate(id, s -> {
            s.setDispatchPending(false);
            s.setLimitPauseOrder(null);
            s.setStatus(SubscriptionStatus.ARCHIVED);
        });
        log.info("Subscription archived: id={}", id);
        return saved;
    }

    /** Only the first scheduler holding this exact active snapshot can enqueue it. */
    @Transactional
    public boolean claimRun(long id, long expectedVersion) {
        return claimRun(id, expectedVersion, Instant.now());
    }

    @Transactional
    public boolean claimRun(long id, long expectedVersion, Instant startedAt) {
        return claimRun(id, expectedVersion, startedAt, null);
    }

    @Transactional
    public boolean claimRun(long id, long expectedVersion, Instant startedAt, Instant from) {
        repository.reserveWriter();
        var subscription = repository.findById(id).orElse(null);
        if (subscription == null || (subscription.getRestoreRunAt() != null
                && startedAt.isBefore(subscription.getRestoreRunAt()))) {
            return false;
        }
        reconcileOwner(subscription.getBotUserId());
        return repository.claimRun(id, expectedVersion, startedAt, from) == 1;
    }

    @Transactional
    public boolean finishDispatch(long id, Instant startedAt) {
        return repository.finishDispatch(id, startedAt) == 1;
    }

    @Transactional
    public ChatSubscription recordRunStarted(long id) {
        return mutate(id, s -> {
            requireActive(s);
            s.setRestoreRunAt(null);
            s.setLastRunAt(Instant.now());
            s.setDispatchRevoked(false);
        });
    }

    // Не бросает NoSuchElementException если подписка удалена между enqueue и завершением —
    // вызывается из Redis Stream ingestion, где RuntimeException → rollback → infinite-retry.
    @Transactional
    public ChatSubscription recordSuccess(long id) {
        return mutateIfPresent(id, "recordSuccess", s -> {
            s.setLastSuccessAt(Instant.now());
            s.setConsecutiveFailures(0);
        });
    }

    // Не бросает если подписка удалена — см. recordSuccess.
    @Transactional
    public ChatSubscription recordFailure(long id) {
        return mutateIfPresent(id, "recordFailure", s -> {
            int failures = s.getConsecutiveFailures() + 1;
            s.setConsecutiveFailures(failures);
            s.setLastFailureAt(Instant.now());
            if (failures >= 2) {
                s.setDispatchPending(false);
                s.setLimitPauseOrder(null);
                s.setStatus(SubscriptionStatus.PAUSED);
                log.warn("Subscription paused after consecutive failures: id={} failures={}", id, failures);
            }
        });
    }

    /** Marks a delivered confirmation only if the owner has not confirmed or changed this row meanwhile. */
    @Transactional
    public boolean markConfirmSentIfUnchanged(long id, Instant expectedLastConfirmAt) {
        return markConfirmSentIfUnchanged(id, expectedLastConfirmAt, null);
    }

    @Transactional
    public boolean markConfirmSentIfUnchanged(long id, Instant expectedLastConfirmAt, String token) {
        return repository.markConfirmSentIfUnchanged(id, expectedLastConfirmAt, Instant.now(), token) == 1;
    }

    /** Archives a subscription only if its same active confirmation is still overdue. */
    @Transactional
    public boolean archiveIfStillDue(long id, Instant expectedConfirmSentAt, Instant archiveCutoff) {
        return repository.archiveIfStillDue(id, expectedConfirmSentAt, archiveCutoff, Instant.now()) == 1;
    }

    /** Archives a recipient rejected as unreachable only while its due confirmation state is unchanged. */
    @Transactional
    public boolean archiveUnreachableIfUnchanged(long id, Instant expectedLastConfirmAt) {
        return repository.archiveUnreachableIfUnchanged(id, expectedLastConfirmAt, Instant.now()) == 1;
    }

    @Transactional
    public ChatSubscription confirmReceived(long id) {
        return confirmReceived(id, null);
    }

    @Transactional
    public ChatSubscription confirmReceived(long id, String token) {
        return resolveConfirmation(id, token, false);
    }

    @Transactional
    public ChatSubscription archiveFromConfirmation(long id, String token) {
        return resolveConfirmation(id, token, true);
    }

    private ChatSubscription resolveConfirmation(long id, String token, boolean archive) {
        return mutate(id, s -> {
            requireActive(s);
            Instant now = Instant.now();
            if (s.getConfirmSentAt() == null || !s.getConfirmSentAt().plus(CONFIRMATION_WINDOW).isAfter(now)
                    || !java.util.Objects.equals(s.getConfirmToken(), token)) {
                throw new NoSuchElementException("Confirmation is no longer pending");
            }
            s.setConfirmToken(null);
            s.setConfirmSentAt(null);
            s.setConfirmReminderAt(null);
            if (archive) {
                s.setDispatchPending(false);
                s.setLimitPauseOrder(null);
                s.setStatus(SubscriptionStatus.ARCHIVED);
            } else {
                s.setLastConfirmAt(now);
            }
        });
    }

    @Transactional
    public boolean claimConfirmationReminder(long id, Instant sentAt, Instant now, Instant archiveCutoff,
                                             Instant reminderCutoff) {
        return repository.claimConfirmationReminder(id, sentAt, now, archiveCutoff, reminderCutoff) == 1;
    }

    @Transactional(readOnly = true)
    public List<ChatSubscription> listForUser(long botUserId) {
        return repository.findAllByBotUserId(botUserId);
    }

    @Transactional(readOnly = true)
    public Page<ChatSubscription> listForUser(long botUserId, Pageable pageable) {
        return repository.findAllByBotUserId(botUserId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ChatSubscription> listAll(Pageable pageable) {
        return repository.findAll(pageable);
    }

    @Transactional(readOnly = true)
    public Optional<ChatSubscription> findById(long id) {
        return repository.findById(id);
    }

    private static void requireActive(ChatSubscription subscription) {
        if (subscription.getStatus() != SubscriptionStatus.ACTIVE) {
            throw new NoSuchElementException("Active subscription not found");
        }
    }

    private ChatSubscription findExistingById(long id) {
        repository.reserveWriter();
        return repository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("ChatSubscription not found: id=" + id));
    }

    // Find → mutate → bump updatedAt → save. Бросает NoSuchElement если нет —
    // для API-эндпоинтов (pause/archive/etc.), где удалённая
    // подписка должна вернуть 404, а не молчаливое no-op.
    private ChatSubscription mutate(long id, Consumer<ChatSubscription> mutator) {
        ChatSubscription subscription = findExistingById(id);
        mutator.accept(subscription);
        subscription.setUpdatedAt(Instant.now());
        return repository.save(subscription);
    }

    // То же, но без NoSuchElement — для callbacks из Redis Stream ingestion,
    // где подписка могла исчезнуть между enqueue и завершением (расовое условие).
    // RuntimeException там → rollback → infinite-retry. Возвращает null + warn.
    private ChatSubscription mutateIfPresent(long id, String op, Consumer<ChatSubscription> mutator) {
        repository.reserveWriter();
        ChatSubscription subscription = repository.findById(id).orElse(null);
        if (subscription == null) {
            log.warn("{}: subscription not found: id={}", op, id);
            return null;
        }
        if (subscription.getStatus() == SubscriptionStatus.ARCHIVED || subscription.isDispatchRevoked()) {
            return subscription;
        }
        mutator.accept(subscription);
        subscription.setUpdatedAt(Instant.now());
        return repository.save(subscription);
    }
}
