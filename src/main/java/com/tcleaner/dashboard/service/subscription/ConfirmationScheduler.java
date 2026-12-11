package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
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
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
        for (ChatSubscription sub : due) {
            try {
                BotLanguage lang = resolveLang(sub.getBotUserId());
                String token = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                InlineKeyboardMarkup kb = keyboards.subConfirmKeyboard(lang, sub.getId(), token);
                BotMessenger.SendOutcome outcome = messenger.trySendWithKeyboardOutcome(sub.getBotUserId(),
                        i18n.msg(lang, "bot.sub.confirm.request"), kb);
                switch (outcome) {
                    case DELIVERED -> {
                        if (subscriptionService.markConfirmSentIfUnchanged(sub.getId(), sub.getLastConfirmAt(), token)) {
                            log.info("Confirmation prompt sent for subscription {}", sub.getId());
                        } else {
                            log.info("Confirmation state changed while sending prompt for subscription {}", sub.getId());
                        }
                    }
                    case RECIPIENT_UNREACHABLE -> {
                        if (subscriptionService.archiveUnreachableIfUnchanged(sub.getId(), sub.getLastConfirmAt())) {
                            log.info("Archived subscription {} after Telegram rejected its recipient", sub.getId());
                        }
                    }
                    case RETRYABLE_FAILURE -> {
                        errorsCounter.increment();
                        log.warn("Confirmation delivery for subscription {} will be retried", sub.getId());
                    }
                    case PERMANENT_FAILURE -> {
                        errorsCounter.increment();
                        log.error("Permanent Telegram request failure for subscription {}; leaving confirmation due",
                                sub.getId());
                    }
                }
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to send confirmation for subscription {}: {}", sub.getId(), e.getMessage(), e);
            }
        }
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
        for (ChatSubscription sub : due) {
            try {
                if (!subscriptionService.archiveIfStillDue(sub.getId(), sub.getConfirmSentAt(), archiveCutoff)) {
                    log.info("Subscription {} confirmation changed before archive", sub.getId());
                    continue;
                }
                BotLanguage lang = resolveLang(sub.getBotUserId());
                messenger.trySend(sub.getBotUserId(), i18n.msg(lang, "bot.sub.archived"));
                log.info("Subscription {} archived after 48h without confirmation", sub.getId());
            } catch (Exception e) {
                errorsCounter.increment();
                log.error("Failed to archive subscription {}: {}", sub.getId(), e.getMessage(), e);
            }
        }
    }

    private BotLanguage resolveLang(long botUserId) {
        return userUpserter.resolveLanguage(botUserId);
    }
}
