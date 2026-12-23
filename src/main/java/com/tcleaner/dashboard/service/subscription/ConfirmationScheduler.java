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

/**
 * Планировщик confirmation-flow для подписок.
 *
 * <p>Ежедневно в 10:00 МСК (07:00 UTC) выполняет два прохода:
 * <ol>
 *   <li><b>sendConfirmationPrompts</b> — находит ACTIVE-подписки, у которых
 *       {@code lastConfirmAt} старше 7 дней и {@code confirmSentAt == NULL},
 *       отправляет пользователю сообщение с inline-кнопкой подтверждения
 *       начинает 48-часовой срок только после доставки; недоступный адресат архивируется
 *       сразу при неизменном состоянии подтверждения. Временные ошибки и ошибки запроса
 *       (например, неверный payload или токен) остаются due для повтора/исправления.</li>
 *   <li><b>archiveUnconfirmed</b> — находит ACTIVE-подписки, у которых
 *       {@code confirmSentAt} старше 48 часов (пользователь не ответил),
 *       переводит в статус ARCHIVED только если тот же запрос всё ещё просрочен,
 *       затем уведомляет пользователя об архивировании.</li>
 * </ol>
 *
 * <p>Ошибка при обработке одной подписки не прерывает обработку остальных —
 * исключение логируется и итерация продолжается.
 */
@Service
@ConditionalOnExpression("'${telegram.bot.token:}' != ''")
public class ConfirmationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ConfirmationScheduler.class);

    private static final int CARD_SIZE = 20;
    private static final Duration CONFIRM_THRESHOLD = Duration.ofDays(7);
    private static final Duration ARCHIVE_THRESHOLD = Duration.ofHours(48);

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

    /**
     * Точка входа планировщика. Запускается ежедневно в 10:00 МСК (07:00 UTC).
     * Cron-выражение конфигурируется через {@code subscription.confirmation.cron},
     * дефолт — {@code 0 0 7 * * *}.
     */
    @Scheduled(cron = "${subscription.confirmation.cron:0 0 7 * * *}")
    public void tick() {
        MDC.put("cycle_id", UUID.randomUUID().toString());
        MDC.put("scheduler", "confirmation");
        cyclesCounter.increment();
        try {
            Instant now = Instant.now();
            sendConfirmationPrompts(now);
            archiveUnconfirmed(now);
        } catch (Exception e) {
            errorsCounter.increment();
            log.error("Critical error in ConfirmationScheduler: {}", e.getMessage(), e);
        } finally {
            MDC.remove("cycle_id");
            MDC.remove("scheduler");
        }
    }

    /**
     * Первый проход: отправляет confirmation-запрос для подписок,
     * у которых {@code lastConfirmAt} старше 7 дней и запрос ещё не отправлялся.
     *
     * <p>Для каждой подходящей подписки:
     * <ol>
     *   <li>Резолвит язык пользователя.</li>
     *   <li>Отправляет сообщение с inline-кнопкой подтверждения.</li>
     *   <li>После доставки запускает timeout; временные сбои остаются due, а Telegram 403
     *       архивирует недоступного адресата только при неизменном состоянии строки.</li>
     * </ol>
     *
     * @param now текущий момент времени (передаётся из {@link #tick()})
     */
    void sendConfirmationPrompts(Instant now) {
        List<ChatSubscription> due = repository.findDueForConfirmation(now.minus(CONFIRM_THRESHOLD));
        // A daily tick sends one card per owner. The 48-hour clock never starts for deferred rows.
        var groups = due.stream().collect(Collectors.groupingBy(ChatSubscription::getBotUserId,
                LinkedHashMap::new, Collectors.toList()));
        groups.forEach((owner, rows) -> {
            try {
                sendCard(owner, rows.stream().limit(CARD_SIZE).toList());
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to prepare a confirmation card", e);
            }
        });
    }

    private void sendCard(long owner, List<ChatSubscription> rows) {
        BotLanguage lang = resolveLang(owner);
        boolean group = rows.size() > 1;
        var chats = repository.confirmationChats(rows.stream().map(ChatSubscription::getChatRefId).distinct().toList())
                .stream().collect(Collectors.toMap(Chat::getId, c -> c));
        var tokens = new LinkedHashMap<Long, String>();
        StringBuilder text = new StringBuilder(i18n.msg(lang, group ? "bot.sub.confirm.batch" : "bot.sub.confirm.request"));
        for (var row : rows) {
            String token = (group ? "g" : "") + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            tokens.put(row.getId(), token);
            if (row.getChatRefId() == null) continue;
            text.append(group ? "\n" + tokens.size() + ". " : "\n\n");
            text.append(scheduleLabel(row, chats.get(row.getChatRefId()), lang));
        }
        long first = rows.getFirst().getId();
        var keyboard = group ? keyboards.confirmationChoices(tokens)
                : keyboards.subConfirmKeyboard(lang, first, tokens.get(first));
        var outcome = messenger.trySendWithKeyboardOutcome(owner, text.toString(), keyboard);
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
     * Второй проход: архивирует подписки, в которых пользователь не ответил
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
