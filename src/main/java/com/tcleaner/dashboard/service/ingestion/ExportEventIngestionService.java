package com.tcleaner.dashboard.service.ingestion;

import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ExportEvent;
import com.tcleaner.dashboard.domain.ExportSource;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import com.tcleaner.dashboard.service.subscription.SubscriptionService;
import com.tcleaner.dashboard.service.stats.StatsCacheInvalidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeParseException;

// Идемпотентность по UNIQUE(task_id): late-arriving completed до started → merge COALESCE(new, old).
// Экспорт учитывается один раз, сообщения и байты — по разнице вкладов успешных событий.
@Service
public class ExportEventIngestionService {

    private static final Logger log = LoggerFactory.getLogger(ExportEventIngestionService.class);

    private final ExportEventRepository eventRepository;
    private final BotUserUpserter botUserUpserter;
    private final ChatUpserter chatUpserter;
    private final SubscriptionService subscriptionService;
    private final StatsCacheInvalidator statsCacheInvalidator;

    public ExportEventIngestionService(
            ExportEventRepository eventRepository,
            BotUserUpserter botUserUpserter,
            ChatUpserter chatUpserter,
            SubscriptionService subscriptionService,
            StatsCacheInvalidator statsCacheInvalidator
    ) {
        this.eventRepository = eventRepository;
        this.botUserUpserter = botUserUpserter;
        this.chatUpserter = chatUpserter;
        this.subscriptionService = subscriptionService;
        this.statsCacheInvalidator = statsCacheInvalidator;
    }

    @Transactional
    public void ingest(StatsEventPayload payload) {
        if (payload == null || payload.getType() == null) {
            log.warn("Пропуск события без type");
            return;
        }
        try {
            switch (payload.getType()) {
                case BOT_USER_SEEN -> handleBotUserSeen(payload);
                case EXPORT_STARTED -> upsertEvent(payload, ExportStatus.QUEUED);
                case EXPORT_COMPLETED -> upsertEvent(payload, ExportStatus.COMPLETED);
                case EXPORT_FAILED -> upsertEvent(payload, ExportStatus.FAILED);
                case EXPORT_CANCELLED -> upsertEvent(payload, ExportStatus.CANCELLED);
                case EXPORT_BYTES_MEASURED -> upsertEvent(payload, null);
            }
        } catch (Exception ex) {
            // Re-throw: @Transactional откатывает частичный upsert (chat/user/event),
            // иначе failure после части writes оставлял БД в несогласованном состоянии.
            // Upstream (StatsStreamConsumer#onMessage) не ACK'нет запись и запланирует
            // адресный retry; at-least-once + идемпотентность task_id страхуют от повторов.
            log.error("Ошибка ingest события {} (task={}): {}",
                    payload.getType(), payload.getTaskId(), ex.getMessage(), ex);
            throw ex;
        }
    }

    private void handleBotUserSeen(StatsEventPayload payload) {
        if (payload.getBotUserId() == null) {
            log.warn("bot_user.seen без bot_user_id — пропуск");
            return;
        }
        botUserUpserter.upsertProfile(
                payload.getBotUserId(),
                payload.getUsername(),
                payload.getDisplayName(),
                payload.getTs());
    }

    private void upsertEvent(StatsEventPayload payload, ExportStatus desiredStatus) {
        if (payload.getTaskId() == null || payload.getTaskId().isBlank()) {
            log.warn("{} без task_id — пропуск", payload.getType());
            return;
        }
        Instant now = Instant.now();
        eventRepository.reserveWriter();
        ExportEvent existing = eventRepository.findByTaskId(payload.getTaskId()).orElse(null);

        if (existing == null) {
            if (!hasMinimalFieldsForInsert(payload)) {
                // A failed STARTED can still be pending in the stream. Let its retry or
                // a terminal event create the row, without retrying an orphan forever.
                Instant ts = payload.getTs();
                if (payload.getType() == StatsEventType.EXPORT_BYTES_MEASURED && ts != null
                        && ts.isAfter(now.minusSeconds(300)) && !ts.isAfter(now.plusSeconds(60))) {
                    throw new org.springframework.dao.TransientDataAccessResourceException(
                            "Waiting for export metadata for " + payload.getTaskId());
                }
                log.warn("{}(task={}) прилетел первым без bot_user_id/chat — пропуск",
                        payload.getType(), payload.getTaskId());
                return;
            }
            Chat chat = chatUpserter.upsert(
                    payload.getCanonicalChatId(), payload.getChatIdRaw(),
                    payload.getTopicId(), payload.getChatTitle(), payload.getTs());
            BotUser user = botUserUpserter.upsert(
                    payload.getBotUserId(), payload.getUsername(),
                    payload.getDisplayName(), payload.getTs());

            ExportEvent created = ExportEvent.builder()
                    .taskId(payload.getTaskId())
                    .botUserId(user.getBotUserId())
                    .chatRefId(chat.getId())
                    .startedAt(payload.getTs() != null ? payload.getTs() : now)
                    .status(desiredStatus != null ? desiredStatus : ExportStatus.QUEUED)
                    .messagesCount(payload.getMessagesCount())
                    .bytesCount(payload.getBytesCount())
                    .fromDate(parseDate(payload.getFromDate()))
                    .toDate(parseDate(payload.getToDate()))
                    .keywords(payload.getKeywords())
                    .excludeKeywords(payload.getExcludeKeywords())
                    .source(parseSource(payload.getSource()))
                    .errorMessage(payload.getError())
                    .subscriptionId(payload.getSubscriptionId())
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
            if (isTerminal(desiredStatus)) {
                created.setFinishedAt(payload.getTs() != null ? payload.getTs() : now);
            }
            eventRepository.save(created);
            statsCacheInvalidator.afterExportWrite(created.getBotUserId());
            recordFirstOutcome(user, created);
            updateSubscriptionOnTerminal(created, payload);
            return;
        }

        // A terminal event or a measurement may have supplied a provisional start time.
        if (desiredStatus == ExportStatus.QUEUED && payload.getTs() != null
                && payload.getTs().isBefore(existing.getStartedAt())) {
            existing.setStartedAt(payload.getTs());
        }
        ExportStatus prev = existing.getStatus();
        Long prevSubscriptionId = existing.getSubscriptionId();
        long previousMessages = successfulCount(prev, existing.getMessagesCount());
        long previousBytes = successfulCount(prev, existing.getBytesCount());
        coalesce(payload.getMessagesCount(), existing::setMessagesCount);
        coalesce(payload.getBytesCount(), existing::setBytesCount);
        coalesce(parseDate(payload.getFromDate()), existing::setFromDate);
        coalesce(parseDate(payload.getToDate()), existing::setToDate);
        coalesce(payload.getKeywords(), existing::setKeywords);
        coalesce(payload.getExcludeKeywords(), existing::setExcludeKeywords);
        coalesce(payload.getError(), existing::setErrorMessage);
        coalesce(payload.getSubscriptionId(), existing::setSubscriptionId);
        if (payload.getChatTitle() != null || payload.getCanonicalChatId() != null) {
            // Upsert обновляет метаданные чата (title, type), но chat_ref_id события
            // не меняем — late event с другим canonical сломал бы агрегаты по истории.
            chatUpserter.upsert(
                    payload.getCanonicalChatId(), payload.getChatIdRaw(),
                    payload.getTopicId(), payload.getChatTitle(), payload.getTs());
        }
        boolean deliveryOutcomeCorrection = isDeliveryOutcomeCorrection(
                prev, desiredStatus, prevSubscriptionId, payload.getSubscriptionId());
        boolean statusAdvanced = desiredStatus != null && canAdvanceStatus(prev, desiredStatus);
        if (statusAdvanced || deliveryOutcomeCorrection) {
            existing.setStatus(desiredStatus);
            if (deliveryOutcomeCorrection) {
                // A terminal event without subscriptionId describes an intermediate
                // conversion attempt. The later terminal event with subscriptionId is
                // the authoritative delivery outcome for the same task.
                existing.setFinishedAt(payload.getTs() != null ? payload.getTs() : now);
                if (desiredStatus == ExportStatus.COMPLETED) {
                    existing.setErrorMessage(null);
                }
            } else if (isTerminal(desiredStatus) && existing.getFinishedAt() == null) {
                existing.setFinishedAt(payload.getTs() != null ? payload.getTs() : now);
            }
        }
        existing.setUpdatedAt(now);
        ExportEvent saved = eventRepository.save(existing);
        statsCacheInvalidator.afterExportWrite(saved.getBotUserId());

        if (desiredStatus != null && isTerminal(desiredStatus) && !isTerminal(prev)) {
            BotUser user = botUserUpserter.upsert(
                    saved.getBotUserId(), payload.getUsername(),
                    payload.getDisplayName(), payload.getTs());
            recordFirstOutcome(user, saved);
            updateSubscriptionOnTerminal(saved, payload);
            return;
        }

        // Measurements may arrive after completion. A delivery result may also
        // supersede a conversion result. Replays with identical values are a no-op.
        long messageDelta = successfulCount(saved.getStatus(), saved.getMessagesCount()) - previousMessages;
        long byteDelta = successfulCount(saved.getStatus(), saved.getBytesCount()) - previousBytes;
        if (messageDelta != 0 || byteDelta != 0) {
            BotUser user = botUserUpserter.upsert(
                    saved.getBotUserId(), payload.getUsername(),
                    payload.getDisplayName(), payload.getTs());
            user.setTotalMessages(user.getTotalMessages() + messageDelta);
            user.setTotalBytes(user.getTotalBytes() + byteDelta);
        }
        if (shouldApplyLateSubscriptionOutcome(
                prev, desiredStatus, prevSubscriptionId, payload.getSubscriptionId())) {
            updateSubscriptionOnTerminal(saved, payload);
        }
    }

    // CANCELLED не трогаем — юзер сам отменил, consecutive_failures не растёт.
    private void updateSubscriptionOnTerminal(ExportEvent event, StatsEventPayload payload) {
        Long subscriptionId = event.getSubscriptionId();
        if (subscriptionId == null || (event.getStatus() != ExportStatus.COMPLETED
                && event.getStatus() != ExportStatus.FAILED)) {
            return;
        }
        // A reclaimed stream entry still belongs in export history and totals. Only the
        // latest dispatch may change the delivery cursor and consecutive failure count.
        Instant boundary = subscriptionBoundary(payload);
        if (boundary != null && subscriptionService.findById(subscriptionId)
                .map(sub -> sub.getLastRunAt())
                .filter(run -> boundary.isBefore(run.truncatedTo(ChronoUnit.SECONDS))).isPresent()) {
            return;
        }
        try {
            if (event.getStatus() == ExportStatus.COMPLETED) {
                subscriptionService.recordSuccess(subscriptionId);
            } else {
                subscriptionService.recordFailure(subscriptionId);
            }
        } catch (RuntimeException ex) {
            log.warn("Не удалось обновить lifecycle подписки {} по событию task={}: {}",
                    subscriptionId, event.getTaskId(), ex.getMessage());
        }
    }

    private static Instant subscriptionBoundary(StatsEventPayload payload) {
        // The scheduler sends a UTC local timestamp, inclusive to one second. A retry
        // may be published after the next job started, so prefer that exact window.
        String end = payload.getToDate();
        if (end != null && end.length() > 10) {
            try {
                return LocalDateTime.parse(end).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                // Older workers may supply only a date or no usable window.
            }
        }
        return payload.getTs();
    }

    private static void recordFirstOutcome(BotUser user, ExportEvent event) {
        ExportStatus status = event.getStatus();
        if (status == ExportStatus.COMPLETED || status == ExportStatus.FAILED) {
            user.setTotalExports(user.getTotalExports() + 1);
            user.setTotalMessages(user.getTotalMessages() + successfulCount(status, event.getMessagesCount()));
            user.setTotalBytes(user.getTotalBytes() + successfulCount(status, event.getBytesCount()));
        }
    }

    private static long successfulCount(ExportStatus status, Long value) {
        return status == ExportStatus.COMPLETED && value != null ? value : 0L;
    }

    private static boolean hasMinimalFieldsForInsert(StatsEventPayload p) {
        return p.getBotUserId() != null
                && ((p.getChatIdRaw() != null && !p.getChatIdRaw().isBlank())
                    || (p.getCanonicalChatId() != null && !p.getCanonicalChatId().isBlank()));
    }

    private static boolean isTerminal(ExportStatus status) {
        return status == ExportStatus.COMPLETED
                || status == ExportStatus.FAILED
                || status == ExportStatus.CANCELLED;
    }

    // Предотвращает откат статуса: late started после completed не перезаписывает terminal.
    private static boolean canAdvanceStatus(ExportStatus prev, ExportStatus next) {
        if (prev == null) {
            return true;
        }
        if (isTerminal(prev)) {
            return false;
        }
        return true;
    }

    private static boolean isDeliveryOutcomeCorrection(
            ExportStatus prev, ExportStatus next, Long prevSubscriptionId, Long nextSubscriptionId) {
        boolean correctedTerminalOutcome = (prev == ExportStatus.COMPLETED && next == ExportStatus.FAILED)
                || (prev == ExportStatus.FAILED && next == ExportStatus.COMPLETED);
        return correctedTerminalOutcome
                && prevSubscriptionId == null
                && nextSubscriptionId != null;
    }

    private static boolean shouldApplyLateSubscriptionOutcome(
            ExportStatus prev, ExportStatus next, Long prevSubscriptionId, Long nextSubscriptionId) {
        return next != null
                && isTerminal(next)
                && prevSubscriptionId == null
                && nextSubscriptionId != null
                && (prev == next || isDeliveryOutcomeCorrection(prev, next, prevSubscriptionId, nextSubscriptionId));
    }

    private static <T> void coalesce(T value, java.util.function.Consumer<T> setter) {
        if (value != null) {
            if (value instanceof String s && s.isBlank()) {
                return;
            }
            setter.accept(value);
        }
    }

    private static LocalDate parseDate(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(iso);
        } catch (DateTimeParseException ex) {
            // payload может прийти как datetime: "2026-04-14T00:00:00" — берём только дату
            try {
                return LocalDateTime.parse(iso).toLocalDate();
            } catch (DateTimeParseException ex2) {
                log.warn("Невалидная дата в payload: {}", iso);
                return null;
            }
        }
    }

    private static ExportSource parseSource(String source) {
        if (source == null || source.isBlank()) {
            return ExportSource.BOT;
        }
        try {
            return ExportSource.valueOf(source.toUpperCase());
        } catch (IllegalArgumentException ex) {
            return ExportSource.BOT;
        }
    }
}
