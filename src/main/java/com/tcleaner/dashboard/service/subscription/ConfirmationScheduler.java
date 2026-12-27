package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Sends new confirmation cards and reminders, and archives expired requests. */
@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class ConfirmationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ConfirmationScheduler.class);

    private static final Duration CONFIRM_THRESHOLD = Duration.ofDays(30);
    private static final Duration REMINDER_INTERVAL = Duration.ofHours(6);
    private static final Duration ARCHIVE_THRESHOLD = SubscriptionService.CONFIRMATION_WINDOW;
    private static final java.time.format.DateTimeFormatter DEADLINE = java.time.format.DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm 'UTC'", java.util.Locale.ROOT).withZone(java.time.ZoneOffset.UTC);

    private final ChatSubscriptionRepository repository;
    private final SubscriptionService subscriptionService;
    private final BotMessenger messenger;
    private final BotI18n i18n;
    private final BotKeyboards keyboards;
    private final BotUserUpserter userUpserter;
    private final Counter cyclesCounter;
    private final Counter errorsCounter;

    public ConfirmationScheduler(ChatSubscriptionRepository repository,
                                 SubscriptionService subscriptionService,
                                 BotMessenger messenger,
                                 BotI18n i18n,
                                 BotKeyboards keyboards,
                                 BotUserUpserter userUpserter,
                                 MeterRegistry meterRegistry) {
        this.repository = repository;
        this.subscriptionService = subscriptionService;
        this.messenger = messenger;
        this.i18n = i18n;
        this.keyboards = keyboards;
        this.userUpserter = userUpserter;
        this.cyclesCounter = Counter.builder("subscription.confirmation.cycles").register(meterRegistry);
        this.errorsCounter = Counter.builder("subscription.confirmation.errors").register(meterRegistry);
    }

    @Scheduled(cron = "${subscription.confirmation.cron:0 * * * * *}")
    public void tick() {
        MDC.put("cycle_id", UUID.randomUUID().toString());
        MDC.put("scheduler", "confirmation");
        cyclesCounter.increment();
        try {
            Instant now = Instant.now();
            archiveUnconfirmed(now);
            sendConfirmationReminders(now);
            sendConfirmationPrompts(now);
        } catch (Exception e) {
            errorsCounter.increment();
            log.error("Critical error in ConfirmationScheduler: {}", e.getMessage(), e);
        } finally {
            MDC.remove("cycle_id");
            MDC.remove("scheduler");
        }
    }

    void sendConfirmationPrompts(Instant now) {
        sendCards(repository.findDueForConfirmation(now.minus(CONFIRM_THRESHOLD)), null);
    }

    void sendConfirmationReminders(Instant now) {
        sendCards(repository.findDueForReminder(now.minus(ARCHIVE_THRESHOLD), now.minus(REMINDER_INTERVAL)), now);
    }

    private void sendCards(List<ChatSubscription> due, Instant reminderNow) {
        var groups = due.stream().collect(Collectors.groupingBy(ChatSubscription::getBotUserId,
                LinkedHashMap::new, Collectors.toList()));
        groups.forEach((owner, rows) -> {
            try {
                sendCard(owner, rows.stream().limit(BotKeyboards.CONFIRMATION_CARD_SIZE).toList(), reminderNow);
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to prepare a confirmation card", e);
            }
        });
    }

    private void sendCard(long owner, List<ChatSubscription> rows, Instant reminderNow) {
        boolean reminder = reminderNow != null;
        if (reminder) {
            rows = rows.stream().filter(row -> subscriptionService.claimConfirmationReminder(row.getId(),
                    row.getConfirmSentAt(), reminderNow, reminderNow.minus(ARCHIVE_THRESHOLD),
                    reminderNow.minus(REMINDER_INTERVAL))).toList();
            if (rows.isEmpty()) return;
        }
        BotLanguage lang = resolveLang(owner);
        boolean group = rows.size() > 1;
        var chats = repository.confirmationChats(rows.stream().map(ChatSubscription::getChatRefId).distinct().toList())
                .stream().collect(Collectors.toMap(Chat::getId, c -> c));
        var tokens = new LinkedHashMap<Long, String>();
        String key = reminder ? "bot.sub.confirm.reminder"
                : group ? "bot.sub.confirm.batch" : "bot.sub.confirm.request";
        StringBuilder text = new StringBuilder(i18n.msg(lang, key));
        for (var row : rows) {
            String token = reminder ? row.getConfirmToken()
                    : (group ? "g" : "") + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            tokens.put(row.getId(), token);
            if (row.getChatRefId() == null && !reminder) continue;
            text.append(group ? "\n" + tokens.size() + ". " : "\n\n");
            text.append(scheduleLabel(row, chats.get(row.getChatRefId()), lang));
            if (reminder) {
                text.append(" · ").append(DEADLINE.format(row.getConfirmSentAt().plus(ARCHIVE_THRESHOLD)));
            }
        }
        long first = rows.getFirst().getId();
        var keyboard = group ? keyboards.confirmationChoices(lang, tokens)
                : keyboards.subConfirmKeyboard(lang, first, tokens.get(first));
        var outcome = messenger.trySendWithKeyboardOutcome(owner, text.toString(), keyboard);
        if (reminder) {
            if (outcome != BotMessenger.SendOutcome.DELIVERED) {
                errorsCounter.increment();
                log.warn("Confirmation reminder was not delivered: {}", outcome);
            }
            return;
        }
        for (var row : rows) {
            try {
                switch (outcome) {
                    case DELIVERED -> subscriptionService.markConfirmSentIfUnchanged(row.getId(),
                            row.getLastConfirmAt(), tokens.get(row.getId()));
                    case RECIPIENT_UNREACHABLE -> subscriptionService.archiveUnreachableIfUnchanged(
                            row.getId(), row.getLastConfirmAt());
                    case RETRYABLE_FAILURE, PERMANENT_FAILURE -> {
                        errorsCounter.increment();
                        log.warn("Confirmation was not delivered: {}", outcome);
                        return;
                    }
                }
            } catch (RuntimeException error) {
                errorsCounter.increment();
                log.error("Failed to record confirmation for subscription {}", row.getId(), error);
            }
        }
    }

    private String scheduleLabel(ChatSubscription row, Chat chat, BotLanguage lang) {
        String name = chat == null ? "#" + row.getChatRefId() : chat.getChatIdRaw();
        if (name.length() > 96) name = name.substring(0, 95) + "…";
        if (chat != null && chat.getTopicId() != null) name += " / " + chat.getTopicId();
        int period = List.of(24, 48, 72, 168).indexOf(row.getPeriodHours());
        return name + " · " + i18n.msg(lang, "bot.subui.period." + period) + " · "
                + row.getDesiredTimeMsk() + (lang == BotLanguage.RU ? " МСК" : " MSK");
    }

    /**
     * Архивирует подписки, в которых пользователь не ответил
     * на запрос подтверждения в течение 48 часов.
     *
     * <p>Для каждой подходящей подписки:
     * <ol>
     *   <li>Архивирует только если тот же запрос подтверждения всё ещё просрочен.</li>
     *   <li>Резолвит язык пользователя.</li>
     *   <li>Отправляет уведомление об архивировании через {@link BotMessenger#trySend}.</li>
     * </ol>
     *
     * @param now текущий момент времени (передаётся из {@link #tick()})
     */
    void archiveUnconfirmed(Instant now) {
        Instant archiveCutoff = now.minus(ARCHIVE_THRESHOLD);
        List<ChatSubscription> due = repository.findDueForArchive(archiveCutoff);
        var archived = new LinkedHashMap<Long, Integer>();
        for (ChatSubscription sub : due) {
            try {
                if (!subscriptionService.archiveIfStillDue(sub.getId(), sub.getConfirmSentAt(), archiveCutoff)) {
                    log.info("Subscription {} confirmation changed before archive", sub.getId());
                    continue;
                }
                archived.merge(sub.getBotUserId(), 1, Integer::sum);
                log.info("Subscription {} archived after 48h without confirmation", sub.getId());
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to archive subscription {}: {}", sub.getId(), e.getMessage(), e);
            }
        }
        archived.forEach((owner, count) -> {
            try {
                var lang = resolveLang(owner);
                messenger.trySend(owner, count == 1 ? i18n.msg(lang, "bot.sub.archived")
                        : i18n.msg(lang, "bot.sub.archived.batch", count));
            } catch (RuntimeException error) {
                errorsCounter.increment();
                log.warn("Archive notification failed", error);
            }
        });
    }

    private BotLanguage resolveLang(long botUserId) {
        return userUpserter.resolveLanguage(botUserId);
    }
}
