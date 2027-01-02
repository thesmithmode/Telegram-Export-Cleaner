package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.ExportJobProducer;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class SubscriptionScheduler {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionScheduler.class);
    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");

    // Keep the early-start window short; the 5-minute cron can start a job up to
    // roughly 5 minutes before desired time while the low-priority queue protects manual work.
    private static final Duration EARLY_START_BUFFER = Duration.ofMinutes(5);
    private static final Duration LATE_START_WINDOW = Duration.ofHours(6);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final ChatSubscriptionRepository repository;
    private final SubscriptionService subscriptionService;
    private final ExportJobProducer jobProducer;
    private final ChatRepository chatRepository;
    private Long lastServed;
    private final Counter cyclesCounter;
    private final Counter errorsCounter;

    public SubscriptionScheduler(ChatSubscriptionRepository repository,
                                  SubscriptionService subscriptionService,
                                  ExportJobProducer jobProducer,
                                  ChatRepository chatRepository,
                                  MeterRegistry meterRegistry) {
        this.repository = repository;
        this.subscriptionService = subscriptionService;
        this.jobProducer = jobProducer;
        this.chatRepository = chatRepository;
        this.cyclesCounter = Counter.builder("subscription.scheduler.cycles").register(meterRegistry);
        this.errorsCounter = Counter.builder("subscription.scheduler.errors").register(meterRegistry);
    }

    @Scheduled(cron = "${subscription.scheduler.cron:0 */5 * * * *}")
    public void runDueSubscriptions() {
        String cycleId = UUID.randomUUID().toString();
        MDC.put("cycle_id", cycleId);
        MDC.put("scheduler", "subscription");
        cyclesCounter.increment();
        try {
            if (jobProducer.maintenanceSeconds() > 0) return;
            subscriptionService.reconcileScheduleLimits();
            long budget = 100 - jobProducer.getSubscriptionQueueLength();
            if (budget <= 0) {
                log.debug("Subscription backlog full; deferring new subscriptions");
                return;
            }

            Instant now = Instant.now();
            List<ChatSubscription> candidates = repository.findDueForRun(now);
            if (candidates.isEmpty()) {
                return;
            }

            Set<Long> chatRefIds = candidates.stream()
                    .map(ChatSubscription::getChatRefId)
                    .collect(Collectors.toSet());

            Map<Long, Chat> chatsById;
            try {
                chatsById = chatRepository.findAllById(chatRefIds).stream()
                        .collect(Collectors.toMap(Chat::getId, c -> c));
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to fetch chats for subscriptions: {}", e.getMessage());
                return;
            }

            processCandidates(candidates, chatsById, now, budget);
        } catch (Exception e) {
            errorsCounter.increment();
            log.error("Critical error in SubscriptionScheduler: {}", e.getMessage(), e);
        } finally {
            MDC.remove("cycle_id");
            MDC.remove("scheduler");
        }
    }

    void processCandidates(List<ChatSubscription> candidates, Map<Long, Chat> chatsById, Instant now, long budget) {
        // Rotate after the last successful owner, including when only one slot opens per tick.
        var queues = new LinkedHashMap<Long, ArrayDeque<ChatSubscription>>();
        for (var row : candidates) {
            queues.computeIfAbsent(row.getBotUserId(), ignored -> new ArrayDeque<>()).add(row);
        }
        var owners = new ArrayDeque<>(queues.keySet());
        if (queues.containsKey(lastServed)) {
            while (!owners.getLast().equals(lastServed)) owners.addLast(owners.removeFirst());
        }
        while (budget > 0 && !owners.isEmpty()) {
            Long owner = owners.removeFirst();
            var queue = queues.get(owner);
            while (!queue.isEmpty()) {
                var row = queue.removeFirst();
                if (processCandidate(row, chatsById.get(row.getChatRefId()), now)) {
                    lastServed = owner;
                    budget--;
                    break;
                }
            }
            if (!queue.isEmpty()) owners.addLast(owner);
        }
    }

    boolean processCandidate(ChatSubscription sub, Chat chat, Instant now) {
        MDC.put("subscription_id", String.valueOf(sub.getId()));
        try {
            Instant startedAt = now.truncatedTo(ChronoUnit.SECONDS);
            Instant from;
            if (sub.isDispatchPending()) {
                // Recreate exactly the same interval after a crash or a lost Redis reply.
                if (!subscriptionService.mayDispatchPending(sub.getId(), sub.getVersion())) {
                    return false;
                }
                startedAt = sub.getLastRunAt();
                from = sub.getDispatchFromAt();
                if (from == null) {
                    // A claim written by the previous release used a fixed-length window.
                    from = startedAt.minus(Duration.ofHours(sub.getDispatchPeriodHours()));
                }
                if (startedAt.isBefore(now.minus(Duration.ofDays(7)))) {
                    errorsCounter.increment();
                    log.error("Subscription {} dispatch expired before acknowledgment", sub.getId());
                    subscriptionService.finishDispatch(sub.getId(), startedAt);
                    return false;
                }
            } else {
                if (!isDue(sub, now)) {
                    return false;
                }
                from = rangeStart(sub, startedAt);
                if (!subscriptionService.claimRun(sub.getId(), sub.getVersion(), startedAt, from)) {
                    return false;
                }
            }
            if (chat == null) {
                errorsCounter.increment();
                log.error("Chat not found for subscription {}", sub.getId());
                if (subscriptionService.finishDispatch(sub.getId(), startedAt)) {
                    subscriptionService.recordFailure(sub.getId());
                }
                return false;
            }
            try {
                enqueueOne(sub, chat, from, startedAt);
            } catch (com.tcleaner.bot.ExportAccess.PremiumRequired expired) {
                // A late replay may be entirely outside the free window after a plan expires.
                subscriptionService.finishDispatch(sub.getId(), startedAt);
                return false;
            }
            subscriptionService.finishDispatch(sub.getId(), startedAt);
            return true;
        } catch (Exception e) {
            // Redis may have accepted the job. A retry uses the same dispatch identity,
            // so an ambiguous response must not pause the subscription as a failed export.
            errorsCounter.increment();
            log.error("Subscription {} dispatch failed: {}", sub.getId(), e.getMessage());
            return false;
        } finally {
            MDC.remove("subscription_id");
        }
    }

    boolean isDue(ChatSubscription sub, Instant now) {
        if (sub.getRestoreRunAt() != null) {
            return !now.isBefore(sub.getRestoreRunAt());
        }
        return isInDesiredWindow(sub, now) && isPeriodElapsed(sub, now);
    }

    static Instant nextRestoreSlot(ChatSubscription sub, Instant now) {
        LocalTime desired = LocalTime.parse(sub.getDesiredTimeMsk(), HHMM);
        Instant previous = anchor(sub);
        if (previous == null) {
            var today = now.atZone(MSK).with(desired);
            return (today.toInstant().isAfter(now) ? today : today.plusDays(1)).toInstant();
        }
        // A claim can cross midnight on either side of the scheduled Moscow date.
        var claim = previous.atZone(MSK);
        var date = claim.toLocalDate();
        LocalTime start = desired.minus(EARLY_START_BUFFER);
        LocalTime end = desired.plus(LATE_START_WINDOW);
        if (start.isAfter(desired) && !claim.toLocalTime().isBefore(start)) {
            date = date.plusDays(1);
        } else if (end.isBefore(desired) && claim.toLocalTime().isBefore(end)) {
            date = date.minusDays(1);
        }
        Instant first = date.atTime(desired).atZone(MSK).toInstant();
        Duration period = Duration.ofHours(sub.getPeriodHours());
        // Even when an early claim precedes its nominal time, that slot is already taken.
        long intervals = Math.max(1, Duration.between(first, now).dividedBy(period) + 1);
        return first.plus(period.multipliedBy(intervals));
    }

    boolean isInDesiredWindow(ChatSubscription sub, Instant now) {
        return inWindow(sub, now, false);
    }

    private boolean inWindow(ChatSubscription sub, Instant now, boolean firstRun) {
        LocalTime desired = LocalTime.parse(sub.getDesiredTimeMsk(), HHMM);
        LocalTime current = now.atZone(MSK).toLocalTime();
        LocalTime start = desired.minus(EARLY_START_BUFFER);
        LocalTime end = desired.plus(LATE_START_WINDOW);
        // At 00:00–00:04 the early buffer opens yesterday. A recurring slot stays
        // open through today, with the elapsed-period check preventing an extra run.
        if (start.isAfter(desired) && !firstRun) {
            Instant previous = anchor(sub);
            if (previous != null) {
                var next = previous.atZone(MSK).plusHours(sub.getPeriodHours());
                // An early run belongs to tomorrow. Never subtract the buffer twice.
                var opens = next.with(start);
                if (next.toLocalTime().isBefore(start)) opens = opens.minusDays(1);
                return !now.isBefore(opens.toInstant());
            }
        }
        if (start.isAfter(end)) {
            return !current.isBefore(start) || current.isBefore(end);
        }
        // Recurring jobs may catch up later that day if the worker was busy.
        return !current.isBefore(start) && (!firstRun || current.isBefore(end));
    }

    private static Instant anchor(ChatSubscription sub) {
        // A slow delivery must not move the next slot. Older rows may lack a claim timestamp.
        return sub.getLastRunAt() != null ? sub.getLastRunAt() : latest(sub.getLastSuccessAt(), sub.getLastFailureAt());
    }

    boolean isPeriodElapsed(ChatSubscription sub, Instant now) {
        Instant anchor = anchor(sub);
        if (anchor == null) {
            return now.isAfter(sub.getSinceDate()) && inWindow(sub, now, true);
        }
        Instant nextRunMin = anchor.plus(Duration.ofHours(sub.getPeriodHours())).minus(EARLY_START_BUFFER);
        return !now.isBefore(nextRunMin);
    }

    private static Instant latest(Instant... instants) {
        Instant max = null;
        for (Instant i : instants) {
            if (i != null && (max == null || i.isAfter(max))) {
                max = i;
            }
        }
        return max;
    }

    static Instant rangeStart(ChatSubscription sub, Instant end) {
        Duration period = Duration.ofHours(sub.getPeriodHours());
        Instant previous = sub.getLastRunAt();
        Instant success = sub.getLastSuccessAt();
        Instant failure = sub.getLastFailureAt();
        // Both Telegram bounds are inclusive to one second. Continue only from a delivered window.
        // On first run, failed or unknown delivery, or a long interruption, use one regular period.
        if (previous != null && success != null && !success.isBefore(previous)
                && (failure == null || failure.isBefore(success))
                && !previous.isBefore(end.minus(period.multipliedBy(2))) && previous.isBefore(end)) {
            Instant from = previous.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
            if (sub.getRestoreRunAt() != null && from.isBefore(end.minus(period))) {
                return end.minus(period);
            }
            return from;
        }
        return end.minus(period);
    }

    private void enqueueOne(ChatSubscription sub, Chat chat, Instant from, Instant now) {
        String chatIdentifier = chat.getCanonicalChatId();

        // Усекаем до секунд: Python worker валидирует формат до HH:MM:SS,
        // наносекунды из Instant.now() отправляют job в DLQ.
        // Диапазон строим в UTC: worker (ensure_utc) трактует naive datetime как UTC.
        // Если отправлять МСК без offset, последние 3 часа (МСК) выпадают из выборки.
        LocalDateTime ldtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        boolean preserveLinks = sub.isDispatchPending() ? sub.isDispatchPreserveLinks() : sub.isPreserveLinks();
        String fromIso = LocalDateTime.ofInstant(from, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String toIso = ldtUtc.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);

        String taskId = jobProducer.enqueueSubscription(sub.getBotUserId(), sub.getBotUserId(),
                chatIdentifier, chat.getTopicId(), fromIso, toIso, sub.getId(), preserveLinks);
        log.info("Subscription {} enqueued as {} for chat {}", sub.getId(), taskId, chatIdentifier);
    }
}
