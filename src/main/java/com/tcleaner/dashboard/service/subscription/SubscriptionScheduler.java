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
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final ChatSubscriptionRepository repository;
    private final SubscriptionService subscriptionService;
    private final ExportJobProducer jobProducer;
    private final ChatRepository chatRepository;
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

            for (ChatSubscription sub : candidates) {
                if (processCandidate(sub, chatsById.get(sub.getChatRefId()), now) && --budget == 0) {
                    break;
                }
            }
        } catch (Exception e) {
            errorsCounter.increment();
            log.error("Critical error in SubscriptionScheduler: {}", e.getMessage(), e);
        } finally {
            MDC.remove("cycle_id");
            MDC.remove("scheduler");
        }
    }

    private boolean processCandidate(ChatSubscription sub, Chat chat, Instant now) {
        MDC.put("subscription_id", String.valueOf(sub.getId()));
        try {
            Instant startedAt = now.truncatedTo(ChronoUnit.SECONDS);
            if (sub.isDispatchPending()) {
                // Recreate exactly the same interval after a crash or a lost Redis reply.
                if (!repository.existsByIdAndVersionAndStatusAndDispatchPendingTrue(sub.getId(), sub.getVersion(),
                        com.tcleaner.dashboard.domain.SubscriptionStatus.ACTIVE)) {
                    return false;
                }
                startedAt = sub.getLastRunAt();
                if (startedAt.isBefore(now.minus(Duration.ofDays(7)))) {
                    errorsCounter.increment();
                    log.error("Subscription {} dispatch expired before acknowledgment", sub.getId());
                    subscriptionService.finishDispatch(sub.getId(), startedAt);
                    return false;
                }
            } else {
                if (!isInDesiredWindow(sub, now) || !isPeriodElapsed(sub, now)) {
                    return false;
                }
                if (!subscriptionService.claimRun(sub.getId(), sub.getVersion(), startedAt)) {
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
            enqueueOne(sub, chat, startedAt);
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

    boolean isInDesiredWindow(ChatSubscription sub, Instant now) {
        return inWindow(sub, now, false);
    }

    private boolean inWindow(ChatSubscription sub, Instant now, boolean firstRun) {
        LocalTime desired = LocalTime.parse(sub.getDesiredTimeMsk(), HHMM);
        LocalTime current = now.atZone(MSK).toLocalTime();
        LocalTime start = desired.minus(EARLY_START_BUFFER);
        LocalTime end = desired.plusHours(6);
        // Either endpoint can cross midnight. Both gates must admit the same overnight window.
        if (start.isAfter(end)) {
            return !current.isBefore(start) || current.isBefore(end);
        }
        // Recurring jobs may catch up later that day if the worker was busy.
        return !current.isBefore(start) && (!firstRun || current.isBefore(end));
    }

    boolean isPeriodElapsed(ChatSubscription sub, Instant now) {
        // Якорь — последнее "событие" по подписке: успех, попытка или провал.
        // Без учёта lastRunAt scheduler зацикливался каждые 5 мин, пока worker не завершится
        // и ingestion не проставит lastSuccessAt. lastFailureAt аналогично блокирует повтор
        // до следующего окна периода (consecutive_failures=2 → PAUSED обрабатывается отдельно).
        Instant anchor = latest(sub.getLastSuccessAt(), sub.getLastRunAt(), sub.getLastFailureAt());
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

    private void enqueueOne(ChatSubscription sub, Chat chat, Instant now) {
        String chatIdentifier = chat.getCanonicalChatId();

        // Усекаем до секунд: Python worker валидирует формат до HH:MM:SS,
        // наносекунды из Instant.now() отправляют job в DLQ.
        // Диапазон строим в UTC: worker (ensure_utc) трактует naive datetime как UTC.
        // Если отправлять МСК без offset, последние 3 часа (МСК) выпадают из выборки.
        LocalDateTime ldtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        int hours = sub.isDispatchPending() ? sub.getDispatchPeriodHours() : sub.getPeriodHours();
        boolean preserveLinks = sub.isDispatchPending() ? sub.isDispatchPreserveLinks() : sub.isPreserveLinks();
        String fromIso = ldtUtc.minusHours(hours).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String toIso = ldtUtc.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);

        String taskId = jobProducer.enqueueSubscription(sub.getBotUserId(), sub.getBotUserId(),
                chatIdentifier, chat.getTopicId(), fromIso, toIso, sub.getId(), preserveLinks);
        log.info("Subscription {} enqueued as {} for chat {}", sub.getId(), taskId, chatIdentifier);
    }
}
