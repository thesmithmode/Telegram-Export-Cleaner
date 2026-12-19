package com.tcleaner.dashboard.service.ingestion;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.ExportEvent;
import com.tcleaner.dashboard.domain.ExportStatus;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.events.StatsEventPayload;
import com.tcleaner.dashboard.events.StatsEventType;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.repository.ExportEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Проверяет merge-семантику ingestion-сервиса:
 * <ul>
 *   <li>повтор события по {@code task_id} → одна строка (идемпотентность)</li>
 *   <li>late {@code completed} до {@code started} → строка создаётся со всеми полями</li>
 *   <li>terminal → terminal повторно не инкрементит {@code totalExports}</li>
 *   <li>{@code bytes_measured} дописывает bytes, не меняя статус</li>
 * </ul>
 */
@SpringBootTest
@Transactional
@DisplayName("ExportEventIngestionService")
class ExportEventIngestionServiceTest {

    @Autowired
    private ExportEventIngestionService service;

    @Autowired
    private ExportEventRepository events;

    @Autowired
    private BotUserRepository users;

    @Autowired
    private ChatRepository chats;

    @Autowired
    private ChatSubscriptionRepository subscriptions;

    @MockitoBean
    private TelegramExporter mockExporter;

    private static final long USER_ID = 42L;
    private static final String TASK = "task-xyz";
    private static final Instant TS = Instant.parse("2026-04-15T12:00:00Z");

    @Test
    @DisplayName("bot_user.seen создаёт/обновляет BotUser")
    void handlesBotUserSeen() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.BOT_USER_SEEN)
                .botUserId(USER_ID).username("alice").displayName("Alice")
                .ts(TS).build());

        BotUser user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getUsername()).isEqualTo("alice");
        assertThat(user.getFirstSeen()).isEqualTo(TS);
    }

    @Test
    @DisplayName("export.started создаёт событие со статусом QUEUED и привязкой к chat/user")
    void startedCreatesQueuedRow() {
        service.ingest(started());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.QUEUED);
        assertThat(ev.getBotUserId()).isEqualTo(USER_ID);
        assertThat(chats.findById(ev.getChatRefId())).isPresent();
        assertThat(users.findById(USER_ID)).isPresent();
    }

    @Test
    @DisplayName("повторный started по тому же task_id не плодит дубликатов")
    void repeatedStartedIsIdempotent() {
        service.ingest(started());
        service.ingest(started());

        assertThat(events.findByTaskId(TASK)).isPresent();
        assertThat(events.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("started → completed: статус и финальные метрики сохранены, totalExports += 1")
    void startedThenCompletedAggregates() {
        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(100L).bytesCount(2048L)
                .status("completed").ts(TS.plusSeconds(30)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(ev.getMessagesCount()).isEqualTo(100L);
        assertThat(ev.getBytesCount()).isEqualTo(2048L);
        assertThat(ev.getFinishedAt()).isEqualTo(TS.plusSeconds(30));

        BotUser user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isEqualTo(100L);
        assertThat(user.getTotalBytes()).isEqualTo(2048L);
    }

    @Test
    @DisplayName("late completed до started: запись создаётся со статусом COMPLETED (recovery)")
    void lateCompletedBeforeStartedRecovers() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .messagesCount(50L).bytesCount(1024L)
                .status("completed").ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(ev.getBytesCount()).isEqualTo(1024L);
    }

    @Test
    void delayedStartRestoresOriginalDayWithoutReopeningCompletedExport() {
        Instant end = TS.plusSeconds(86400);
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID).chatIdRaw("@chat").canonicalChatId("-100777")
                .messagesCount(50L).bytesCount(1024L).status("completed").ts(end).build());
        service.ingest(started());
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).ts(TS.plusSeconds(60)).build());
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_STARTED).taskId(TASK).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStartedAt()).isEqualTo(TS);
        assertThat(ev.getFinishedAt()).isEqualTo(end);
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(ev.getBytesCount()).isEqualTo(1024L);
    }

    @Test
    @DisplayName("completed повторно не инкрементит totalExports второй раз")
    void doubleCompletedDoesNotDoubleBump() {
        service.ingest(started());
        StatsEventPayload completed = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(TS.plusSeconds(30)).build();

        service.ingest(completed);
        service.ingest(completed);

        BotUser user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isEqualTo(10L);
    }

    @Test
    @DisplayName("повторный CANCELLED не создаёт дубликат и не меняет терминальный статус")
    void duplicateCancellationRemainsIdempotent() {
        service.ingest(started());
        StatsEventPayload cancelled = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(TASK).botUserId(USER_ID)
                .status("cancelled").ts(TS.plusSeconds(30)).build();

        service.ingest(cancelled);
        service.ingest(cancelled);

        ExportEvent event = events.findByTaskId(TASK).orElseThrow();
        assertThat(events.count()).isEqualTo(1);
        assertThat(event.getStatus()).isEqualTo(ExportStatus.CANCELLED);
        assertThat(event.getFinishedAt()).isEqualTo(TS.plusSeconds(30));
        assertThat(users.findById(USER_ID).orElseThrow().getTotalExports()).isZero();
    }

    @Test
    @DisplayName("bytes_measured дописывает байты, не меняя статус")
    void bytesMeasuredUpdatesBytesOnly() {
        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK).bytesCount(4096L)
                .ts(TS.plusSeconds(10)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.QUEUED);
        assertThat(ev.getBytesCount()).isEqualTo(4096L);
    }

    @Test
    @DisplayName("failed/cancelled после completed не откатывают статус")
    void terminalStatusIsSticky() {
        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(TS.plusSeconds(30)).build());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).error("late fail").status("failed")
                .ts(TS.plusSeconds(60)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.COMPLETED);
    }

    @Test
    @DisplayName("событие без task_id — просто пропуск, без исключения")
    void missingTaskIdSkipped() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .botUserId(USER_ID).chatIdRaw("@c").ts(TS).build());

        assertThat(events.count()).isZero();
    }

    @Test
    void clearedUsernameSurvivesOlderEvents() {
        handlesBotUserSeen();
        service.ingest(StatsEventPayload.builder().type(StatsEventType.BOT_USER_SEEN)
                .botUserId(USER_ID).ts(TS.plusSeconds(5)).build());
        service.ingest(StatsEventPayload.builder().type(StatsEventType.BOT_USER_SEEN)
                .botUserId(USER_ID).username("alice").ts(TS).build());
        assertThat(users.findById(USER_ID).orElseThrow().getUsername()).isNull();
    }

    @Test
    void transientMeasurementBeforeTaskCanRetry() {
        var measure = StatsEventPayload.builder().type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK).bytesCount(500L).ts(Instant.now()).build();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.ingest(measure))
                .isInstanceOf(org.springframework.dao.TransientDataAccessResourceException.class);
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID).chatIdRaw("@chat").ts(Instant.now()).build());
        service.ingest(measure);
        assertThat(events.findByTaskId(TASK).orElseThrow().getBytesCount()).isEqualTo(500L);
    }

    @Test
    @DisplayName("первое событие без bot_user_id/chat — пропуск")
    void firstEventWithoutKeyFieldsSkipped() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK).bytesCount(10L).ts(Instant.EPOCH).build());

        assertThat(events.findByTaskId(TASK)).isEmpty();
    }

    @Test
    @DisplayName("fromDate/toDate в формате datetime (T00:00:00) корректно парсятся")
    void dateTimeFormatParsedAsLocalDate() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .chatTitle("Test Chat").source("bot").status("queued")
                .fromDate("2026-04-14T00:00:00")
                .toDate("2026-04-16T00:00:00")
                .ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getFromDate()).isNotNull();
        assertThat(ev.getFromDate().toString()).isEqualTo("2026-04-14");
        assertThat(ev.getToDate()).isNotNull();
        assertThat(ev.getToDate().toString()).isEqualTo("2026-04-16");
    }

    @Test
    @DisplayName("fromDate в формате yyyy-MM-dd также корректно парсится")
    void plainDateFormatParsed() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .chatTitle("Test Chat").source("bot").status("queued")
                .fromDate("2026-04-14")
                .ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getFromDate()).isNotNull();
        assertThat(ev.getFromDate().toString()).isEqualTo("2026-04-14");
    }

    // ─── updateSubscriptionOnTerminal: мост ingestion → subscription lifecycle ─
    //
    // Без этих проверок цикл подписки (1 экспорт раз в 5 мин вместо раз в 24ч)
    // мог бы вернуться: если recordSuccess перестанет вызываться на COMPLETED,
    // scheduler.isPeriodElapsed никогда не "упрётся" в свежий lastSuccessAt.

    @Test
    @DisplayName("terminal COMPLETED с subscriptionId → recordSuccess (lastSuccessAt выставлен, consecutiveFailures=0)")
    void completedUpdatesSubscriptionLifecycle() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 2);

        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(TS.plusSeconds(30)).build());

        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getLastSuccessAt()).isNotNull();
        assertThat(after.getConsecutiveFailures()).isZero();
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    @DisplayName("terminal FAILED с subscriptionId → recordFailure (consecutiveFailures++)")
    void failedIncrementsConsecutiveFailures() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 0);

        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .error("boom").status("failed")
                .ts(TS.plusSeconds(30)).build());

        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getLastFailureAt()).isNotNull();
        assertThat(after.getConsecutiveFailures()).isEqualTo(1);
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    @DisplayName("две подряд FAILED → подписка PAUSED")
    void twoFailuresInARowPause() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 1);

        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .error("boom").status("failed")
                .ts(TS.plusSeconds(30)).build());

        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(after.getConsecutiveFailures()).isEqualTo(2);
    }


    @Test
    @DisplayName("late final COMPLETED with subscriptionId records success after conversion completed without subscription")
    void lateSubscriptionCompletedRecordsSuccess() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 1);

        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(TS.plusSeconds(30)).build());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .status("completed").ts(TS.plusSeconds(40)).build());

        ExportEvent event = events.findByTaskId(TASK).orElseThrow();
        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(event.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(event.getSubscriptionId()).isEqualTo(sub.getId());
        assertThat(after.getLastSuccessAt()).isNotNull();
        assertThat(after.getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("delivery FAILED with subscriptionId overrides conversion completed without subscription")
    void lateSubscriptionFailureOverridesConversionCompleted() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 1);

        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(TS.plusSeconds(30)).build());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .error("telegram delivery failed").status("failed")
                .ts(TS.plusSeconds(40)).build());

        ExportEvent event = events.findByTaskId(TASK).orElseThrow();
        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(event.getStatus()).isEqualTo(ExportStatus.FAILED);
        assertThat(event.getSubscriptionId()).isEqualTo(sub.getId());
        assertThat(after.getLastFailureAt()).isNotNull();
        assertThat(after.getConsecutiveFailures()).isEqualTo(2);
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        var user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isZero();
        assertThat(user.getTotalBytes()).isZero();
    }

    @Test
    void lateByteCorrectionsReconcileCompletedTotalsWithoutCountingAnotherExport() {
        service.ingest(started());
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID).messagesCount(10L).ts(TS.plusSeconds(10)).build());

        for (long bytes : new long[]{4096L, 4096L, 3072L}) {
            service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_BYTES_MEASURED)
                    .taskId(TASK).bytesCount(bytes).ts(TS.plusSeconds(20)).build());
            assertThat(events.findByTaskId(TASK).orElseThrow().getBytesCount()).isEqualTo(bytes);
            var user = users.findById(USER_ID).orElseThrow();
            assertThat(user.getTotalExports()).isEqualTo(1);
            assertThat(user.getTotalMessages()).isEqualTo(10L);
            assertThat(user.getTotalBytes()).isEqualTo(bytes);
        }
    }

    @Test
    @DisplayName("successful subscription retry overrides failed conversion attempt without subscription")
    void successfulSubscriptionRetryOverridesFailedConversionAttempt() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 1);
        Instant failedAt = TS.plusSeconds(30);
        Instant completedAt = TS.plusSeconds(40);

        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .error("truncated stream").status("failed")
                .ts(failedAt).build());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(completedAt).build());

        ExportEvent event = events.findByTaskId(TASK).orElseThrow();
        BotUser user = users.findById(USER_ID).orElseThrow();
        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(event.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(event.getSubscriptionId()).isEqualTo(sub.getId());
        assertThat(event.getErrorMessage()).isNull();
        assertThat(event.getFinishedAt()).isEqualTo(completedAt);
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isEqualTo(10L);
        assertThat(user.getTotalBytes()).isEqualTo(100L);
        assertThat(after.getLastSuccessAt()).isNotNull();
        assertThat(after.getConsecutiveFailures()).isZero();
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    @DisplayName("replayed successful subscription retry is idempotent")
    void replayedSuccessfulSubscriptionRetryIsIdempotent() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 1);
        Instant completedAt = TS.plusSeconds(40);
        StatsEventPayload completed = StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .messagesCount(10L).bytesCount(100L)
                .status("completed").ts(completedAt).build();

        service.ingest(started());
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .error("truncated stream").status("failed")
                .ts(TS.plusSeconds(30)).build());
        service.ingest(completed);
        ChatSubscription afterFirstSuccess = subscriptions.findById(sub.getId()).orElseThrow();
        Instant firstSuccessAt = afterFirstSuccess.getLastSuccessAt();

        service.ingest(completed);

        ExportEvent event = events.findByTaskId(TASK).orElseThrow();
        BotUser user = users.findById(USER_ID).orElseThrow();
        ChatSubscription afterReplay = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(events.count()).isEqualTo(1);
        assertThat(event.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(event.getFinishedAt()).isEqualTo(completedAt);
        assertThat(event.getErrorMessage()).isNull();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isEqualTo(10L);
        assertThat(user.getTotalBytes()).isEqualTo(100L);
        assertThat(afterReplay.getLastSuccessAt()).isEqualTo(firstSuccessAt);
        assertThat(afterReplay.getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("terminal CANCELLED с subscriptionId → lifecycle не трогается (ручная отмена юзером)")
    void cancelledDoesNotMutateSubscription() {
        ChatSubscription sub = newActiveSubscription(USER_ID, 0);
        Instant preUpdated = sub.getUpdatedAt();

        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(TASK).botUserId(USER_ID)
                .subscriptionId(sub.getId())
                .status("cancelled")
                .ts(TS.plusSeconds(30)).build());

        ChatSubscription after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getLastSuccessAt()).isNull();
        assertThat(after.getLastFailureAt()).isNull();
        assertThat(after.getConsecutiveFailures()).isZero();
        assertThat(after.getUpdatedAt()).isEqualTo(preUpdated);
    }

    @Test
    void byteMeasurementFirstPreservesQueueStateAndLateCompletionRetainsChatIdentity() {
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK).botUserId(USER_ID).canonicalChatId("-100777").fromDate(" ")
                .bytesCount(81L).build());
        var queued = events.findByTaskId(TASK).orElseThrow();
        assertThat(queued.getStatus()).isEqualTo(ExportStatus.QUEUED);
        assertThat(queued.getFinishedAt()).isNull();
        assertThat(queued.getFromDate()).isNull();
        long chatRef = queued.getChatRefId();

        Instant before = Instant.now();
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).canonicalChatId("-100999").chatTitle("Different canonical ID").build());
        var completed = events.findByTaskId(TASK).orElseThrow();
        assertThat(completed.getChatRefId()).isEqualTo(chatRef);
        assertThat(completed.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(completed.getFinishedAt()).isBetween(before.minusSeconds(1), Instant.now());
        var user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isZero();
        assertThat(user.getTotalBytes()).isEqualTo(81L);
    }

    @Test
    void delayedPreviousDeliveryDoesNotMarkTheNewerFailedWindowAsDelivered() {
        var sub = newActiveSubscription(USER_ID, 0);
        Instant latestRun = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        Instant previousRun = latestRun.minusSeconds(86400);
        sub.setLastRunAt(latestRun);
        subscriptions.saveAndFlush(sub);

        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("sub_latest").botUserId(USER_ID).canonicalChatId("-100888").chatIdRaw("-100888")
                .source("subscription").subscriptionId(sub.getId()).ts(latestRun.plusSeconds(60))
                .toDate(LocalDateTime.ofInstant(latestRun, ZoneOffset.UTC).toString()).build());
        // A pending stream entry from yesterday is reclaimed after today's failure.
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId("sub_previous").botUserId(USER_ID).canonicalChatId("-100888").chatIdRaw("-100888")
                .source("subscription").subscriptionId(sub.getId()).ts(previousRun.plusSeconds(60))
                .toDate(LocalDateTime.ofInstant(previousRun, ZoneOffset.UTC).toString()).build());

        assertThat(events.findByTaskId("sub_previous").orElseThrow().getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(events.findByTaskId("sub_latest").orElseThrow().getStatus()).isEqualTo(ExportStatus.FAILED);
        var after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getConsecutiveFailures()).isEqualTo(1);
        assertThat(after.getLastFailureAt()).isNotNull();
        assertThat(after.getLastSuccessAt() == null || after.getLastSuccessAt().isBefore(latestRun)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void previousFailureDoesNotPauseCurrentSubscriptionEvenWhenReplayedLater(boolean explicitWindow) {
        var sub = newActiveSubscription(USER_ID, 1);
        Instant latestRun = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        sub.setLastRunAt(latestRun);
        subscriptions.saveAndFlush(sub);

        // A recovery journal can publish a fresh timestamp for an older job. A
        // legacy stream entry instead carries its original terminal time alone.
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId("sub_retry").botUserId(USER_ID).canonicalChatId("-100888").chatIdRaw("-100888")
                .source("subscription").subscriptionId(sub.getId())
                .ts(explicitWindow ? latestRun.plusSeconds(60) : latestRun.minusSeconds(86340))
                .toDate(explicitWindow ? LocalDateTime.ofInstant(latestRun.minusSeconds(86400), ZoneOffset.UTC)
                        .toString() : null).build());

        var after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(after.getConsecutiveFailures()).isEqualTo(1);
        assertThat(after.getLastFailureAt()).isNull();
        assertThat(events.findByTaskId("sub_retry").orElseThrow().getStatus()).isEqualTo(ExportStatus.FAILED);
    }

    @Test
    void exactWindowEndWinsOverEarlierWorkerClockForCurrentDelivery() {
        var sub = newActiveSubscription(USER_ID, 1);
        Instant latestRun = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        sub.setLastRunAt(latestRun.plusMillis(123));
        subscriptions.saveAndFlush(sub);
        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).subscriptionId(sub.getId()).ts(latestRun.minusSeconds(1))
                .toDate(LocalDateTime.ofInstant(latestRun, ZoneOffset.UTC).toString()).build());

        var after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getConsecutiveFailures()).isZero();
        assertThat(after.getLastSuccessAt()).isNotNull();
    }

    @Test
    void lateUntaggedConversionFailureCannotOverwriteAlreadyCompletedDelivery() {
        var sub = newActiveSubscription(USER_ID, 1);
        service.ingest(started(sub.getId()));
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).subscriptionId(sub.getId()).ts(TS.plusSeconds(5)).build());
        var lastSuccess = subscriptions.findById(sub.getId()).orElseThrow().getLastSuccessAt();

        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).ts(TS.plusSeconds(10)).build());

        assertThat(events.findByTaskId(TASK).orElseThrow().getStatus()).isEqualTo(ExportStatus.COMPLETED);
        var after = subscriptions.findById(sub.getId()).orElseThrow();
        assertThat(after.getLastSuccessAt()).isEqualTo(lastSuccess);
        assertThat(after.getLastFailureAt()).isNull();
        assertThat(after.getConsecutiveFailures()).isZero();
    }

    @Test
    void successWithoutMeasuredCountsClearsSubscriptionFailuresWithoutInventingTotals() {
        var sub = newActiveSubscription(USER_ID, 1);
        service.ingest(started());
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).ts(TS.plusSeconds(5)).build());
        Instant before = Instant.now();
        service.ingest(StatsEventPayload.builder().type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).subscriptionId(sub.getId()).build());

        var completed = events.findByTaskId(TASK).orElseThrow();
        assertThat(completed.getStatus()).isEqualTo(ExportStatus.COMPLETED);
        assertThat(completed.getFinishedAt()).isBetween(before.minusSeconds(1), Instant.now());
        var user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isEqualTo(1);
        assertThat(user.getTotalMessages()).isZero();
        assertThat(user.getTotalBytes()).isZero();
        assertThat(subscriptions.findById(sub.getId()).orElseThrow().getConsecutiveFailures()).isZero();
    }

    private ChatSubscription newActiveSubscription(long botUserId, int failures) {
        Instant now = Instant.now();

        // FK constraints: bot_user_id → bot_users, chat_ref_id → chats
        users.save(BotUser.builder()
                .botUserId(botUserId)
                .firstSeen(now).lastSeen(now)
                .totalExports(0).totalMessages(0L).totalBytes(0L)
                .build());
        Chat chat = chats.save(Chat.builder()
                .canonicalChatId("-100888").chatIdRaw("-100888")
                .firstSeen(now).lastSeen(now)
                .build());

        return subscriptions.save(ChatSubscription.builder()
                .botUserId(botUserId)
                .chatRefId(chat.getId())
                .periodHours(24)
                .desiredTimeMsk("09:00")
                .sinceDate(now.minusSeconds(25 * 3600L))
                .status(SubscriptionStatus.ACTIVE)
                .consecutiveFailures(failures)
                .lastConfirmAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private static StatsEventPayload started(Long subscriptionId) {
        return StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK)
                .botUserId(USER_ID)
                .chatIdRaw("@chat")
                .canonicalChatId("-100777")
                .chatTitle("Test Chat")
                .source("bot")
                .status("queued")
                .subscriptionId(subscriptionId)
                .ts(TS)
                .build();
    }

    private static StatsEventPayload started() {
        return StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK)
                .botUserId(USER_ID)
                .chatIdRaw("@chat")
                .canonicalChatId("-100777")
                .chatTitle("Test Chat")
                .source("bot")
                .status("queued")
                .ts(TS)
                .build();
    }

    // ─── Edge-cases: null payload, null type, невалидные парсеры ─────────────

    @Test
    @DisplayName("ingest(null) — тихий пропуск без исключения")
    void ingestNullPayloadIsSilent() {
        service.ingest(null);

        assertThat(events.count()).isZero();
    }

    @Test
    @DisplayName("ingest payload без type — тихий пропуск (warn log)")
    void ingestPayloadWithoutTypeIsSilent() {
        service.ingest(StatsEventPayload.builder()
                .taskId("orphan-no-type").botUserId(USER_ID).ts(TS).build());

        assertThat(events.count()).isZero();
    }

    @Test
    @DisplayName("BOT_USER_SEEN без bot_user_id — пропуск, BotUser не создаётся")
    void botUserSeenWithoutBotUserIdSkipped() {
        long before = users.count();

        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.BOT_USER_SEEN)
                .username("alice").displayName("Alice").ts(TS).build());

        assertThat(users.count()).isEqualTo(before);
    }

    @Test
    @DisplayName("fromDate в невалидном формате — событие создаётся, fromDate=null")
    void invalidDateFormatResolvedToNull() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .chatTitle("Test Chat").source("bot").status("queued")
                .fromDate("not-a-date-at-all")
                .ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getFromDate()).isNull();
    }

    @Test
    @DisplayName("source=blank — резолвится в ExportSource.BOT")
    void blankSourceResolvedToBot() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .chatTitle("Test Chat").source("   ").status("queued")
                .ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getSource()).isEqualTo(com.tcleaner.dashboard.domain.ExportSource.BOT);
    }

    @Test
    @DisplayName("source=unknown_string — fallback к ExportSource.BOT")
    void invalidSourceFallsBackToBot() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .chatTitle("Test Chat").source("VERY_UNKNOWN_SOURCE").status("queued")
                .ts(TS).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getSource()).isEqualTo(com.tcleaner.dashboard.domain.ExportSource.BOT);
    }

    @Test
    @DisplayName("первый event с bot_user_id, но без chat — пропуск (нет minimal fields)")
    void firstEventWithBotUserIdButNoChatSkipped() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_STARTED)
                .taskId(TASK).botUserId(USER_ID)
                .status("queued").ts(TS).build());

        assertThat(events.findByTaskId(TASK)).isEmpty();
    }

    @Test
    @DisplayName("второй ingest с пустыми полями — coalesce не перезаписывает существующие")
    void secondIngestWithNullsPreservesValues() {
        // started заполняет начальные поля
        service.ingest(started());
        // bytes_measured без bytesCount → coalesce пропускает (value == null)
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK)
                .ts(TS.plusSeconds(10)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        // Поля остались как в started() — coalesce пропускал null-fields
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.QUEUED);
        assertThat(ev.getBytesCount()).isNull();
    }

    @Test
    @DisplayName("повторный chatTitle/canonicalChatId — chatUpserter вызван (мост обновления метаданных)")
    void secondIngestUpdatesChatMetadata() {
        service.ingest(started());
        // bytes_measured + chatTitle + canonicalChatId → ветка `chatTitle != null || canonicalChatId != null`
        // срабатывает; canonicalChatId обязателен NOT NULL constraint в chats
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_BYTES_MEASURED)
                .taskId(TASK).bytesCount(2048L)
                .canonicalChatId("-100777")
                .chatIdRaw("@chat")
                .chatTitle("Updated Title")
                .ts(TS.plusSeconds(20)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getBytesCount()).isEqualTo(2048L);
    }

    @Test
    @DisplayName("coalesce с пустой String — пропуск (isBlank ветка)")
    void coalesceSkipsBlankString() {
        service.ingest(started());
        // error="   " (blank) → coalesce не вызывает setter
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_FAILED)
                .taskId(TASK).botUserId(USER_ID)
                .error("   ")  // blank → coalesce пропускает
                .status("failed").ts(TS.plusSeconds(30)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.FAILED);
        assertThat(ev.getErrorMessage()).isNull();  // blank не сохранился
    }

    @Test
    @DisplayName("повторный COMPLETED после CANCELLED — terminal-prev блокирует canAdvanceStatus")
    void cancelledThenCompletedDoesNotAdvance() {
        // started с subscriptionId → init
        service.ingest(started());
        // CANCELLED первым → terminal
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(TASK).botUserId(USER_ID)
                .status("cancelled").ts(TS.plusSeconds(30)).build());
        // Late COMPLETED → canAdvanceStatus(CANCELLED, COMPLETED) == false → статус не меняется
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_COMPLETED)
                .taskId(TASK).botUserId(USER_ID)
                .messagesCount(50L).bytesCount(500L)
                .status("completed").ts(TS.plusSeconds(60)).build());

        ExportEvent ev = events.findByTaskId(TASK).orElseThrow();
        assertThat(ev.getStatus()).isEqualTo(ExportStatus.CANCELLED);
    }

    @Test
    @DisplayName("CANCELLED первым событием — totalExports НЕ инкрементится (юзер отменил)")
    void cancelledFirstEventDoesNotBumpUserTotals() {
        service.ingest(StatsEventPayload.builder()
                .type(StatsEventType.EXPORT_CANCELLED)
                .taskId(TASK).botUserId(USER_ID)
                .chatIdRaw("@chat").canonicalChatId("-100777")
                .status("cancelled").ts(TS).build());

        BotUser user = users.findById(USER_ID).orElseThrow();
        assertThat(user.getTotalExports()).isZero();
    }
}
