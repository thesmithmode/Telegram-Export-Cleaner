package com.tcleaner.dashboard.service.subscription;

import com.tcleaner.core.TelegramExporter;
import com.tcleaner.bot.BotI18n;
import com.tcleaner.bot.BotKeyboards;
import com.tcleaner.bot.BotMessenger;
import com.tcleaner.core.BotLanguage;
import com.tcleaner.dashboard.domain.BotUser;
import com.tcleaner.dashboard.domain.Chat;
import com.tcleaner.dashboard.domain.ChatSubscription;
import com.tcleaner.dashboard.domain.SubscriptionStatus;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.repository.ChatRepository;
import com.tcleaner.dashboard.repository.ChatSubscriptionRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@Transactional
@DisplayName("SubscriptionService")
class SubscriptionServiceTest {

    @Autowired
    private SubscriptionService subscriptionService;

    @Autowired
    private ChatSubscriptionRepository subscriptionRepo;

    @Autowired
    private BotUserRepository botUserRepo;

    @Autowired
    private ChatRepository chatRepo;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Autowired
    private BotUserUpserter botUsers;

    @MockitoBean
    private TelegramExporter mockExporter;

    private static final long BOT_USER_ID = 42L;
    private long chatRefId;

    @BeforeEach
    void seed() {
        Instant now = Instant.now();

        BotUser user = BotUser.builder()
                .botUserId(BOT_USER_ID)
                .username("testuser")
                .displayName("Test User")
                .firstSeen(now)
                .lastSeen(now)
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build();
        botUserRepo.save(user);

        Chat chat = Chat.builder()
                .canonicalChatId("-100123456789")
                .chatIdRaw("-100123456789")
                .chatTitle("Test Chat")
                .chatType("supergroup")
                .firstSeen(now)
                .lastSeen(now)
                .build();
        Chat savedChat = chatRepo.save(chat);
        chatRefId = savedChat.getId();
    }

    // ─── Happy path: create ────────────────────────────────────────────────────

    @Test
    void restorePreservesSettingsAndConsumesTheSlotOnlyWithTheFirstClaim() {
        var row = subscriptionService.create(BOT_USER_ID, chatRefId, 48, "09:15", null, true);
        long id = row.getId();
        jdbc.update("INSERT INTO ai_schedules(id,owner,instruction,key_id,revision,enabled_at,last_task) "
                + "VALUES(?,?,X'0011FF','key','rev',123,'task')", id, BOT_USER_ID);
        Instant previous = Instant.parse("2025-01-03T06:15:00Z");
        row.setLastRunAt(previous);
        row.setDispatchPending(true);
        row.setConsecutiveFailures(1);
        row.setConfirmToken("expired");
        row.setConfirmSentAt(previous);
        row.setConfirmReminderAt(previous);
        entityManager.flush();
        assertThat(subscriptionService.archiveIfStillDue(id, previous, Instant.now())).isTrue();
        var archived = subscriptionRepo.findById(id).orElseThrow();
        long revision = archived.getVersion();
        Instant before = Instant.now();
        var restored = subscriptionService.restore(id, BOT_USER_ID, revision);
        entityManager.flush();
        entityManager.clear();
        var saved = subscriptionRepo.findById(id).orElseThrow();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_schedules WHERE id=? AND owner=? "
                + "AND instruction=X'0011FF' AND key_id='key' AND revision='rev' AND enabled_at=123 AND last_task='task'",
                Integer.class, id, BOT_USER_ID)).isEqualTo(1);
        assertThat(saved.getId()).isEqualTo(restored.getId());
        assertThat(saved.getChatRefId()).isEqualTo(chatRefId);
        assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(saved.getPeriodHours()).isEqualTo(48);
        assertThat(saved.getDesiredTimeMsk()).isEqualTo("09:15");
        assertThat(saved.isPreserveLinks()).isTrue();
        assertThat(saved.getLastConfirmAt()).isAfterOrEqualTo(before.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        assertThat(saved.getConfirmSentAt()).isNull();
        assertThat(saved.getConfirmReminderAt()).isNull();
        assertThat(saved.getConfirmToken()).isNull();
        assertThat(saved.getConsecutiveFailures()).isZero();
        assertThat(saved.getLastRunAt()).isEqualTo(previous);
        assertThat(saved.isDispatchPending()).isFalse();
        assertThat(saved.isDispatchRevoked()).isTrue();
        subscriptionService.recordFailure(id);
        assertThat(saved.getConsecutiveFailures()).isZero();
        Instant next = saved.getRestoreRunAt();
        assertThat(next).isAfter(before);
        long version = saved.getVersion();
        assertThat(subscriptionService.claimRun(id, version, next.minusSeconds(1))).isFalse();
        assertThat(subscriptionService.claimRun(id, revision, next)).isFalse();
        assertThat(subscriptionService.claimRun(id, version, next)).isTrue();
        var claimed = subscriptionRepo.findById(id).orElseThrow();
        assertThat(claimed.getRestoreRunAt()).isNull();
        assertThat(claimed.isDispatchRevoked()).isFalse();
        assertThat(claimed.isDispatchPending()).isTrue();
    }

    @Test
    void archiveActionIsBoundToOwnerAndRevisionAndRespectsQuota() {
        var row = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        long id = row.getId();
        row.setConfirmToken("button");
        row.setConfirmSentAt(Instant.now());
        subscriptionService.archiveFromConfirmation(id, "button");
        entityManager.flush();
        long version = row.getVersion();
        assertThatThrownBy(() -> subscriptionService.restore(id, BOT_USER_ID + 1, version))
                .isInstanceOf(java.util.NoSuchElementException.class);
        var other = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "11:00", null);
        assertThatThrownBy(() -> subscriptionService.restore(id, BOT_USER_ID, version))
                .isInstanceOf(SubscriptionService.ScheduleLimitReached.class);
        assertThat(row.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
        subscriptionService.pause(other.getId());
        subscriptionService.restore(id, BOT_USER_ID, version);
        assertThatThrownBy(() -> subscriptionService.restore(id, BOT_USER_ID, version))
                .isInstanceOf(IllegalStateException.class);
        subscriptionService.updateSchedule(BOT_USER_ID, id, 72, "17:33");
        assertThat(row.getRestoreRunAt().atZone(java.time.ZoneId.of("Europe/Moscow")).toLocalTime())
                .isEqualTo(java.time.LocalTime.of(17, 33));
        subscriptionService.archive(id);
        entityManager.flush();
        assertThatThrownBy(() -> subscriptionService.restore(id, BOT_USER_ID, version))
                .isInstanceOf(IllegalStateException.class);
        assertThat(row.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
    }

    @Test
    @DisplayName("create: создаёт ACTIVE-подписку с заполненными полями и consecutiveFailures=0")
    void createSubscriptionHappyPath() {
        Instant before = Instant.now();
        Instant sinceDate = Instant.now().minusSeconds(3600);

        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", sinceDate);

        Instant after = Instant.now();

        assertThat(sub.getId()).isNotNull();
        assertThat(sub.getBotUserId()).isEqualTo(BOT_USER_ID);
        assertThat(sub.getChatRefId()).isEqualTo(chatRefId);
        assertThat(sub.getPeriodHours()).isEqualTo(24);
        assertThat(sub.getDesiredTimeMsk()).isEqualTo("09:00");
        assertThat(sub.getSinceDate()).isEqualTo(sinceDate);
        assertThat(sub.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(sub.getConsecutiveFailures()).isZero();
        assertThat(sub.getLastConfirmAt()).isBetween(before, after);
        assertThat(sub.getCreatedAt()).isBetween(before, after);
        assertThat(sub.getUpdatedAt()).isBetween(before, after);
    }

    @Test
    void updatingSubscriptionLinksDoesNotChangeTheManualSettingOrSchedule() {
        botUsers.setPreserveLinks(BOT_USER_ID, true);
        ChatSubscription subscription = subscriptionService.create(BOT_USER_ID, chatRefId, 72, "09:27", null);
        assertThat(subscription.isPreserveLinks()).isFalse();
        assertThatThrownBy(() -> subscriptionService.updateLinks(123L, subscription.getId(), true))
                .isInstanceOf(java.util.NoSuchElementException.class);

        subscriptionService.updateLinks(BOT_USER_ID, subscription.getId(), true);
        botUsers.setPreserveLinks(BOT_USER_ID, false);

        var stored = subscriptionService.findById(subscription.getId()).orElseThrow();
        assertThat(stored.isPreserveLinks()).isTrue();
        assertThat(stored.getPeriodHours()).isEqualTo(72);
        assertThat(stored.getDesiredTimeMsk()).isEqualTo("09:27");
        assertThat(botUsers.preservesLinks(BOT_USER_ID)).isFalse();

        subscriptionService.archive(subscription.getId());
        assertThatThrownBy(() -> subscriptionService.updateLinks(BOT_USER_ID, subscription.getId(), false))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }


    @Test
    void archivedSubscriptionCannotBePausedOrConfirmedByStaleActions() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionService.archive(sub.getId());
        assertThatThrownBy(() -> subscriptionService.pause(sub.getId())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId()))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void secondLateFailureNeverRevivesArchive() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionService.recordFailure(sub.getId());
        subscriptionService.archive(sub.getId());
        assertThat(subscriptionService.recordFailure(sub.getId()).getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
    }

    // ─── Happy path: pause ─────────────────────────────────────────────────────

    @Test
    @DisplayName("pause: ACTIVE → PAUSED")
    void pauseChangesStatusToPaused() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", sinceDate);

        ChatSubscription paused = subscriptionService.pause(sub.getId());

        assertThat(paused.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    // ─── Happy path: resume ────────────────────────────────────────────────────

    @Test
    @DisplayName("resume: PAUSED → ACTIVE (нет другой ACTIVE-подписки)")
    void resumeChangesStatusToActive() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "11:00", sinceDate);
        subscriptionService.pause(sub.getId());

        ChatSubscription resumed = subscriptionService.resume(sub.getId());

        assertThat(resumed.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    // ─── Happy path: delete ────────────────────────────────────────────────────

    @Test
    @DisplayName("delete: запись удаляется из БД (hard delete)")
    void deleteRemovesRecord() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "12:00", sinceDate);
        long id = sub.getId();

        subscriptionService.delete(id);

        Optional<ChatSubscription> found = subscriptionRepo.findById(id);
        assertThat(found).isEmpty();
    }

    // ─── Happy path: archive ───────────────────────────────────────────────────

    @Test
    @DisplayName("archive: ACTIVE → ARCHIVED")
    void archiveChangesStatusToArchived() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "13:00", sinceDate);

        ChatSubscription archived = subscriptionService.archive(sub.getId());

        assertThat(archived.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
    }

    // ─── Happy path: recordRunStarted ──────────────────────────────────────────

    @Test
    @DisplayName("recordRunStarted: lastRunAt обновляется до текущего времени")
    void recordRunStartedUpdatesLastRunAt() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "14:00", sinceDate);
        assertThat(sub.getLastRunAt()).isNull();

        Instant before = Instant.now();
        ChatSubscription updated = subscriptionService.recordRunStarted(sub.getId());
        Instant after = Instant.now();

        assertThat(updated.getLastRunAt()).isBetween(before, after);
    }

    // ─── Happy path: recordSuccess ─────────────────────────────────────────────

    @Test
    @DisplayName("recordSuccess: lastSuccessAt обновляется, consecutiveFailures сбрасывается в 0")
    void recordSuccessUpdatesLastSuccessAtAndResetsFailures() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "15:00", sinceDate);
        subscriptionService.recordFailure(sub.getId());

        Instant before = Instant.now();
        ChatSubscription updated = subscriptionService.recordSuccess(sub.getId());
        Instant after = Instant.now();

        assertThat(updated.getLastSuccessAt()).isBetween(before, after);
        assertThat(updated.getConsecutiveFailures()).isZero();
    }

    // ─── Happy path: recordFailure x1 ─────────────────────────────────────────

    @Test
    @DisplayName("recordFailure один раз: consecutiveFailures=1, статус остаётся ACTIVE")
    void recordFailureOnceSetsCounterAndKeepsActive() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "16:00", sinceDate);

        Instant before = Instant.now();
        ChatSubscription updated = subscriptionService.recordFailure(sub.getId());
        Instant after = Instant.now();

        assertThat(updated.getConsecutiveFailures()).isEqualTo(1);
        assertThat(updated.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getLastFailureAt()).isBetween(before, after);
    }

    // ─── Happy path: recordFailure x2 ─────────────────────────────────────────

    @Test
    @DisplayName("recordFailure дважды: consecutiveFailures=2, статус=PAUSED, lastFailureAt обновлён")
    void recordFailureTwicePausesSubscription() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "17:00", sinceDate);
        subscriptionService.recordFailure(sub.getId());

        Instant before = Instant.now();
        ChatSubscription updated = subscriptionService.recordFailure(sub.getId());
        Instant after = Instant.now();

        assertThat(updated.getConsecutiveFailures()).isEqualTo(2);
        assertThat(updated.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(updated.getLastFailureAt()).isBetween(before, after);
    }

    @Test
    @DisplayName("markConfirmSentIfUnchanged: only starts deadline for the same unconfirmed request")
    void markConfirmSentIfUnchangedUsesCompareAndSet() {
        ChatSubscription subscription = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "18:00",
                Instant.now().minusSeconds(3600));
        Instant expectedLastConfirmAt = Instant.now().minusSeconds(10L * 24 * 60 * 60);
        subscription.setLastConfirmAt(expectedLastConfirmAt);
        subscriptionRepo.saveAndFlush(subscription);
        long versionBefore = subscriptionRepo.findById(subscription.getId()).orElseThrow().getVersion();

        assertThat(subscriptionService.markConfirmSentIfUnchanged(subscription.getId(), expectedLastConfirmAt)).isTrue();
        ChatSubscription marked = subscriptionRepo.findById(subscription.getId()).orElseThrow();
        assertThat(marked.getConfirmSentAt()).isNotNull();
        assertThat(marked.getVersion()).isEqualTo(versionBefore + 1);

        subscriptionService.confirmReceived(subscription.getId());
        assertThat(subscriptionService.markConfirmSentIfUnchanged(subscription.getId(), expectedLastConfirmAt)).isFalse();
        assertThat(subscriptionRepo.findById(subscription.getId()).orElseThrow().getConfirmSentAt()).isNull();
    }

    @Test
    @DisplayName("archiveUnreachableIfUnchanged: archives only the same active due request")
    void archiveUnreachableIfUnchangedUsesCompareAndSet() {
        ChatSubscription subscription = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "18:00",
                Instant.now().minusSeconds(3600));
        Instant expectedLastConfirmAt = Instant.now().minusSeconds(10L * 24 * 60 * 60);
        subscription.setLastConfirmAt(expectedLastConfirmAt);
        subscriptionRepo.saveAndFlush(subscription);
        long versionBefore = subscriptionRepo.findById(subscription.getId()).orElseThrow().getVersion();

        assertThat(subscriptionService.archiveUnreachableIfUnchanged(subscription.getId(), expectedLastConfirmAt))
                .isTrue();
        assertThat(subscriptionRepo.findById(subscription.getId()).orElseThrow().getStatus())
                .isEqualTo(SubscriptionStatus.ARCHIVED);
        assertThat(subscriptionRepo.findById(subscription.getId()).orElseThrow().getVersion())
                .isEqualTo(versionBefore + 1);
        assertThat(subscriptionService.archiveUnreachableIfUnchanged(subscription.getId(), expectedLastConfirmAt))
                .isFalse();
    }

    @Test
    void remindersAreClaimedOnceAtEachSixHourBoundaryBeforeExpiry() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        long id = sub.getId();
        Instant first = Instant.parse("2026-04-01T10:00:00Z");
        Instant lastConfirmation = first.minusSeconds(30 * 24 * 3600);
        sub.setLastConfirmAt(lastConfirmation);
        subscriptionRepo.saveAndFlush(sub);
        assertThat(subscriptionRepo.findDueForConfirmation(lastConfirmation.minusSeconds(1))).isEmpty();
        assertThat(subscriptionRepo.findDueForConfirmation(lastConfirmation)).containsExactly(sub);
        sub.setConfirmSentAt(first);
        sub.setConfirmToken("existing");
        subscriptionRepo.saveAndFlush(sub);

        for (int slot = 1; slot < 8; slot++) {
            Instant now = first.plusSeconds(slot * 6 * 3600);
            Instant archiveCutoff = now.minusSeconds(48 * 3600);
            Instant reminderCutoff = now.minusSeconds(6 * 3600);
            assertThat(subscriptionRepo.findDueForReminder(archiveCutoff, reminderCutoff.minusSeconds(1))).isEmpty();
            assertThat(subscriptionRepo.findDueForReminder(archiveCutoff, reminderCutoff))
                    .extracting(ChatSubscription::getId).containsExactly(id);
            assertThat(subscriptionService.claimConfirmationReminder(id, first, now, archiveCutoff, reminderCutoff)).isTrue();
            assertThat(subscriptionService.claimConfirmationReminder(id, first, now, archiveCutoff, reminderCutoff)).isFalse();
            var pending = subscriptionRepo.findById(id).orElseThrow();
            assertThat(pending.getConfirmSentAt()).isEqualTo(first);
            assertThat(pending.getConfirmToken()).isEqualTo("existing");
            assertThat(pending.getConfirmReminderAt()).isEqualTo(now);
        }
        assertThat(subscriptionRepo.findDueForReminder(first, first.plusSeconds(42 * 3600))).isEmpty();
        assertThat(subscriptionRepo.findDueForArchive(first)).extracting(ChatSubscription::getId).containsExactly(id);
    }

    @Test
    void savingAfterReminderStartsANewThirtyDayCycle() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        Instant initial = Instant.now().minusSeconds(7 * 3600);
        sub.setConfirmSentAt(initial);
        sub.setConfirmReminderAt(initial.plusSeconds(6 * 3600));
        sub.setConfirmToken("existing");
        subscriptionRepo.saveAndFlush(sub);

        var saved = subscriptionService.confirmReceived(sub.getId(), "existing");

        assertThat(saved.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(saved.getConfirmSentAt()).isNull();
        assertThat(saved.getConfirmReminderAt()).isNull();
        assertThat(saved.getConfirmToken()).isNull();
        assertThat(saved.getLastConfirmAt()).isAfter(initial);
        assertThat(subscriptionRepo.findDueForConfirmation(saved.getLastConfirmAt().minusSeconds(1))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void archiveActionIsImmediateAndBothActionsRejectExpiredRequests(boolean expired) {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        long id = sub.getId();
        Instant start = Instant.now().minusSeconds(expired ? 48 * 3600 : 7 * 3600);
        sub.setConfirmSentAt(start);
        sub.setConfirmReminderAt(start.plusSeconds(6 * 3600));
        sub.setConfirmToken("existing");
        sub.setDispatchPending(true);
        subscriptionRepo.saveAndFlush(sub);

        if (expired) {
            assertThatThrownBy(() -> subscriptionService.archiveFromConfirmation(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
            assertThatThrownBy(() -> subscriptionService.confirmReceived(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
            assertThat(subscriptionRepo.findById(id).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        } else {
            var archived = subscriptionService.archiveFromConfirmation(id, "existing");
            assertThat(archived.getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
            assertThat(archived.isDispatchPending()).isFalse();
            assertThat(archived.getConfirmSentAt()).isNull();
            assertThat(archived.getConfirmReminderAt()).isNull();
            assertThat(archived.getConfirmToken()).isNull();
            assertThatThrownBy(() -> subscriptionService.confirmReceived(id, "existing"))
                    .isInstanceOf(java.util.NoSuchElementException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("archive scheduler rechecks the confirmation after finding overdue rows")
    void schedulerArchivesOnlyIfConfirmationRemainsOverdue(boolean ownerConfirmed) {
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        Instant sentAt = Instant.now().minusSeconds(3600);
        sub.setConfirmSentAt(sentAt);
        subscriptionRepo.saveAndFlush(sub);
        long versionBefore = sub.getVersion();

        ChatSubscriptionRepository staleCandidates = mock(ChatSubscriptionRepository.class);
        BotMessenger messenger = mock(BotMessenger.class);
        BotI18n i18n = mock(BotI18n.class);
        BotKeyboards keyboards = mock(BotKeyboards.class);
        BotUserUpserter users = mock(BotUserUpserter.class);
        when(staleCandidates.findDueForArchive(any())).thenAnswer(invocation -> {
            List<ChatSubscription> found = subscriptionRepo.findDueForArchive(invocation.getArgument(0));
            assertThat(found).containsExactly(sub);
            if (ownerConfirmed) {
                entityManager.detach(found.get(0));
                subscriptionService.confirmReceived(sub.getId());
                subscriptionRepo.flush();
                assertThat(found.get(0).getConfirmSentAt()).isEqualTo(sentAt);
            }
            return found;
        });
        when(i18n.msg((BotLanguage) null, "bot.sub.archived")).thenReturn("Synthetic archive");
        ConfirmationScheduler scheduler = new ConfirmationScheduler(staleCandidates, subscriptionService,
                messenger, i18n, keyboards, users, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        scheduler.archiveUnconfirmed(sentAt.plusSeconds(49 * 3600));

        ChatSubscription result = subscriptionService.findById(sub.getId()).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(
                ownerConfirmed ? SubscriptionStatus.ACTIVE : SubscriptionStatus.ARCHIVED);
        if (ownerConfirmed) {
            assertThat(result.getConfirmSentAt()).isNull();
            assertThat(result.getLastConfirmAt()).isAfter(sentAt);
            assertThat(result.getVersion()).isEqualTo(versionBefore + 1);
            verify(messenger, times(0)).trySend(anyLong(), anyString());
        } else {
            assertThat(result.getVersion()).isEqualTo(versionBefore + 1);
            verify(messenger).trySend(BOT_USER_ID, "Synthetic archive");
        }
    }

    // ─── Happy path: confirmReceived ───────────────────────────────────────────

    @Test
    @DisplayName("confirmReceived: lastConfirmAt=now, confirmSentAt=null")
    void confirmReceivedUpdatesLastConfirmAtAndClearsSentAt() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "19:00", sinceDate);
        assertThat(subscriptionService.markConfirmSentIfUnchanged(sub.getId(), sub.getLastConfirmAt())).isTrue();

        Instant before = Instant.now();
        ChatSubscription updated = subscriptionService.confirmReceived(sub.getId());
        Instant after = Instant.now();

        assertThat(updated.getLastConfirmAt()).isBetween(before, after);
        assertThat(updated.getConfirmSentAt()).isNull();
    }

    // ─── Happy path: listForUser vs listAll ───────────────────────────────────

    @Test
    @DisplayName("listForUser фильтрует только подписки данного пользователя; listAll возвращает все")
    void listForUserFiltersCorrectlyVsListAll() {
        Instant now = Instant.now();

        // Создаём второго пользователя с отдельным chatRefId
        BotUser otherUser = BotUser.builder()
                .botUserId(99L)
                .username("otheruser")
                .displayName("Other User")
                .firstSeen(now)
                .lastSeen(now)
                .totalExports(0)
                .totalMessages(0L)
                .totalBytes(0L)
                .build();
        botUserRepo.save(otherUser);

        Chat otherChat = Chat.builder()
                .canonicalChatId("-100987654321")
                .chatIdRaw("-100987654321")
                .chatTitle("Other Chat")
                .chatType("supergroup")
                .firstSeen(now)
                .lastSeen(now)
                .build();
        long otherChatRefId = chatRepo.save(otherChat).getId();

        Instant sinceDate = Instant.now().minusSeconds(3600);
        subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", sinceDate);
        subscriptionService.create(99L, otherChatRefId, 48, "10:00", sinceDate);

        List<ChatSubscription> forUser = subscriptionService.listForUser(BOT_USER_ID);
        List<ChatSubscription> all = subscriptionService.listAll(PageRequest.of(0, 100)).getContent();

        assertThat(forUser).hasSize(1);
        assertThat(forUser).allMatch(s -> s.getBotUserId().equals(BOT_USER_ID));
        assertThat(all).hasSizeGreaterThanOrEqualTo(2);
    }

    // ─── Validation: недопустимый periodHours ─────────────────────────────────

    @Test
    @DisplayName("create с невалидным periodHours (99) → IllegalArgumentException про period_hours")
    void createWithInvalidPeriodHoursThrows() {
        Instant sinceDate = Instant.now().minusSeconds(3600);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 99, "09:00", sinceDate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("period_hours");
    }

    // ─── Validation: невалидный desiredTimeMsk ────────────────────────────────

    @Test
    @DisplayName("create с невалидным desiredTimeMsk (25:00) → IllegalArgumentException про HH:MM")
    void createWithInvalidDesiredTimeThrows() {
        Instant sinceDate = Instant.now().minusSeconds(3600);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "25:00", sinceDate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HH:MM");
    }

    @Test
    @DisplayName("create с невалидным desiredTimeMsk (9:00 без ведущего нуля) → IllegalArgumentException про HH:MM")
    void createWithSingleDigitHourThrows() {
        Instant sinceDate = Instant.now().minusSeconds(3600);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "9:00", sinceDate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HH:MM");
    }

    // ─── Validation: sinceDate в будущем ──────────────────────────────────────

    @Test
    @DisplayName("create с sinceDate в будущем → IllegalArgumentException про future")
    void createWithFutureSinceDateThrows() {
        Instant futureDate = Instant.now().plusSeconds(3600);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", futureDate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("future");
    }

    // ─── Validation: sinceDate старше period window ────────────────────────────

    @Test
    @DisplayName("create с sinceDate старше period (24ч): sinceDate=48ч назад → IllegalArgumentException про period window")
    void createWithSinceDateOlderThanPeriodWindowThrows() {
        Instant tooOld = Instant.now().minusSeconds(48 * 3600 + 1);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", tooOld))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("period window");
    }

    // ─── Validation: дублирующаяся ACTIVE при create ──────────────────────────

    @Test
    @DisplayName("create когда у юзера уже есть ACTIVE-подписка → IllegalStateException")
    void createWhenAlreadyActiveThrows() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", sinceDate);

        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 48, "10:00", sinceDate))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SCHEDULE_LIMIT");
    }

    @Test
    @DisplayName("create сохраняет предыдущую PAUSED-подписку")
    void createWhenPausedExists_preservesAndCreates() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription oldSub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", sinceDate);
        subscriptionService.pause(oldSub.getId());

        ChatSubscription newSub = subscriptionService.create(BOT_USER_ID, chatRefId, 48, "10:00", sinceDate);

        assertThat(newSub.getId()).isNotEqualTo(oldSub.getId());
        assertThat(newSub.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        ChatSubscription reloadedOld = subscriptionRepo.findById(oldSub.getId()).orElseThrow();
        assertThat(reloadedOld.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    @Test
    void createWithMultiplePausedSubscriptionsPreservesBoth() {
        var active = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        Instant now = Instant.now();
        var paused = subscriptionRepo.save(ChatSubscription.builder()
                .botUserId(BOT_USER_ID).chatRefId(chatRefId).periodHours(48).desiredTimeMsk("10:00")
                .sinceDate(now).status(SubscriptionStatus.PAUSED).lastConfirmAt(now)
                .createdAt(now).updatedAt(now).build());
        subscriptionService.pause(active.getId());

        var created = subscriptionService.create(BOT_USER_ID, chatRefId, 72, "11:00", null);

        assertThat(created.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscriptionRepo.findAllByBotUserIdAndStatus(BOT_USER_ID, SubscriptionStatus.PAUSED))
                .extracting(ChatSubscription::getId).containsExactlyInAnyOrder(active.getId(), paused.getId());
    }

    // ─── Validation: resume ARCHIVED ──────────────────────────────────────────

    @Test
    @DisplayName("resume: ARCHIVED подписка → IllegalStateException про archived")
    void resumeArchivedSubscriptionThrows() {
        Instant sinceDate = Instant.now().minusSeconds(3600);
        ChatSubscription sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "20:00", sinceDate);
        subscriptionService.archive(sub.getId());

        assertThatThrownBy(() -> subscriptionService.resume(sub.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("archived");
    }

    // ─── Validation: resume при наличии другой ACTIVE ─────────────────────────

    @Test
    @DisplayName("resume когда у юзера уже есть другая ACTIVE → IllegalStateException")
    void resumeWhenAnotherActiveExistsThrows() {
        Instant now = Instant.now();
        Instant sinceDate = now.minusSeconds(3600);

        // Создаём второго пользователя для другого чата, чтобы иметь два отдельных чата
        Chat secondChat = Chat.builder()
                .canonicalChatId("-100555444333")
                .chatIdRaw("-100555444333")
                .chatTitle("Second Chat")
                .chatType("supergroup")
                .firstSeen(now)
                .lastSeen(now)
                .build();
        long secondChatRefId = chatRepo.save(secondChat).getId();

        // Создаём первую подписку (будет ACTIVE)
        ChatSubscription first = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", sinceDate);

        // Имитируем вторую через прямое сохранение в репо (bypassing service, чтобы обойти PAUSED-проверку)
        ChatSubscription second = ChatSubscription.builder()
                .botUserId(BOT_USER_ID)
                .chatRefId(secondChatRefId)
                .periodHours(48)
                .desiredTimeMsk("10:00")
                .sinceDate(sinceDate)
                .status(SubscriptionStatus.PAUSED)
                .consecutiveFailures(0)
                .lastConfirmAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        ChatSubscription savedSecond = subscriptionRepo.save(second);

        // Теперь пытаемся восстановить вторую — но первая уже ACTIVE
        assertThatThrownBy(() -> subscriptionService.resume(savedSecond.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SCHEDULE_LIMIT");
    }

    @Test
    void missingClockTimeIsRejectedAndResumingAnActiveSubscriptionIsIdempotent() {
        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("desired_time_msk");
        var active = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        var resumed = subscriptionService.resume(active.getId());
        assertThat(resumed.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(resumed.getUpdatedAt()).isEqualTo(active.getUpdatedAt());
    }

    @Test
    void workerOutcomeForADeletedSubscriptionIsSafeToAcknowledge() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        subscriptionService.delete(sub.getId());
        assertThat(subscriptionService.recordSuccess(sub.getId())).isNull();
        assertThat(subscriptionService.recordFailure(sub.getId())).isNull();
        assertThat(subscriptionRepo.findById(sub.getId())).isEmpty();
    }

    @Test
    void archivedScheduleAndRunAreImmutableEvenWhenWorkWasAlreadySelected() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionService.archive(sub.getId());
        assertThatThrownBy(() -> subscriptionService.updateSchedule(BOT_USER_ID, sub.getId(), 48, "12:00"))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThatThrownBy(() -> subscriptionService.recordRunStarted(sub.getId()))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThat(subscriptionService.recordSuccess(sub.getId()).getLastSuccessAt()).isNull();
        assertThat(subscriptionService.recordFailure(sub.getId()).getConsecutiveFailures()).isZero();
    }

    @Test
    void reminderInvalidatesOldDispatchSnapshotWithoutCancellingPendingWork() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        long id = sub.getId();
        Instant first = Instant.parse("2026-04-01T10:00:00Z");
        sub.setConfirmSentAt(first);
        sub.setConfirmToken("pending");
        subscriptionRepo.saveAndFlush(sub);
        assertThat(subscriptionService.mayDispatchPending(id, sub.getVersion())).isFalse();
        assertThat(subscriptionService.claimRun(id, sub.getVersion())).isTrue();
        long version = subscriptionRepo.findById(id).orElseThrow().getVersion();
        assertThat(subscriptionService.mayDispatchPending(id, version)).isTrue();

        Instant now = first.plusSeconds(6 * 3600);
        assertThat(subscriptionService.claimConfirmationReminder(id, first, now, now.minusSeconds(48 * 3600), first))
                .isTrue();

        assertThat(subscriptionService.mayDispatchPending(id, version)).isFalse();
        assertThat(subscriptionService.mayDispatchPending(id, version + 1)).isTrue();
    }

    @Test
    void removedScheduleCannotBeClaimedOrDispatchedFromAnOldSnapshot() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        long id = sub.getId();
        subscriptionRepo.flush();
        assertThat(subscriptionService.claimRun(id, sub.getVersion())).isTrue();
        var pending = subscriptionRepo.findById(id).orElseThrow();
        long version = pending.getVersion();
        subscriptionRepo.delete(pending);
        subscriptionRepo.flush();

        assertThat(subscriptionService.mayDispatchPending(id, version)).isFalse();
        assertThat(subscriptionService.claimRun(id, version)).isFalse();
    }

    @Test
    void onlyOneSchedulerCanClaimTheSameActiveVersion() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionRepo.flush();
        long version = sub.getVersion();
        assertThat(subscriptionService.claimRun(sub.getId(), version)).isTrue();
        assertThat(subscriptionService.claimRun(sub.getId(), version)).isFalse();
        var claimed = subscriptionRepo.findById(sub.getId()).orElseThrow();
        assertThat(claimed.getVersion()).isEqualTo(version + 1);
        assertThat(claimed.getLastRunAt()).isNotNull();
        subscriptionService.pause(sub.getId());
        subscriptionRepo.flush();
        assertThat(subscriptionService.claimRun(sub.getId(), claimed.getVersion())).isFalse();
        assertThat(subscriptionService.listForUser(BOT_USER_ID, PageRequest.of(0, 10)).getTotalElements())
                .isEqualTo(1);
    }

    @Test
    void confirmationWithoutAnOutstandingPromptCannotRefreshTheDeadline() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId()))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void restartAfterClaimAndBeforeEnqueueRecoversExactlyOneOriginalWindow() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionRepo.flush();
        assertThat(subscriptionService.claimRun(sub.getId(), sub.getVersion())).isTrue();
        entityManager.clear();
        var claimed = subscriptionRepo.findById(sub.getId()).orElseThrow();
        var producer = mock(com.tcleaner.bot.ExportJobProducer.class);
        when(producer.enqueueSubscription(anyLong(), anyLong(), anyString(), any(), anyString(), anyString(),
                anyLong(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn("sub_fixture");
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        scheduler.runDueSubscriptions();
        entityManager.clear();
        scheduler.runDueSubscriptions();
        var end = java.time.LocalDateTime.ofInstant(claimed.getLastRunAt(), java.time.ZoneOffset.UTC)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var format = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        verify(producer, times(1)).enqueueSubscription(BOT_USER_ID, BOT_USER_ID, "-100123456789", null,
                format.format(end.minusHours(24)), format.format(end), sub.getId(), false);
    }

    @Test
    void deliveredConfirmationCanBeConsumedOnlyOnceAndOnlyByTheMatchingButton() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        assertThat(subscriptionService.markConfirmSentIfUnchanged(sub.getId(), sub.getLastConfirmAt(), "new"))
                .isTrue();
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId(), "old"))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId()))
                .isInstanceOf(java.util.NoSuchElementException.class);
        var confirmed = subscriptionService.confirmReceived(sub.getId(), "new");
        assertThat(confirmed.getConfirmToken()).isNull();
        assertThat(confirmed.getConfirmSentAt()).isNull();
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId(), "new"))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void pausedRunCannotBeDispatchedAfterResumeAndLateAcknowledgmentsCannotClearAnotherRun() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        subscriptionRepo.flush();
        assertThat(subscriptionService.claimRun(sub.getId(), sub.getVersion())).isTrue();
        var pending = subscriptionRepo.findById(sub.getId()).orElseThrow();
        assertThat(pending.isDispatchPending()).isTrue();
        Instant oldRun = pending.getLastRunAt();
        assertThat(subscriptionService.finishDispatch(sub.getId(), pending.getLastRunAt().minusSeconds(1))).isFalse();
        subscriptionService.pause(sub.getId());
        var resumed = subscriptionService.resume(sub.getId());
        assertThat(resumed.isDispatchPending()).isFalse();
        assertThat(resumed.isDispatchRevoked()).isTrue();
        assertThat(resumed.getLastRunAt()).isEqualTo(oldRun);
        assertThat(subscriptionService.finishDispatch(sub.getId(), oldRun)).isFalse();
        subscriptionRepo.flush();
        assertThat(subscriptionService.claimRun(sub.getId(), resumed.getVersion(), oldRun.plusSeconds(1))).isTrue();
        var next = subscriptionRepo.findById(sub.getId()).orElseThrow();
        assertThat(next.isDispatchRevoked()).isFalse();
        assertThat(next.isDispatchPending()).isTrue();
    }

    @Test
    void scheduleChangeIsPersistedWithoutResettingConfirmationOrRunHistory() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", Instant.now().minusSeconds(3600));
        Instant run = Instant.parse("2026-03-22T11:00:00Z");
        sub.setLastRunAt(run);
        sub.setLastConfirmAt(run);
        subscriptionService.updateSchedule(BOT_USER_ID, sub.getId(), 48, "21:45");
        entityManager.flush();
        entityManager.clear();

        var saved = subscriptionRepo.findById(sub.getId()).orElseThrow();
        assertThat(saved.getPeriodHours()).isEqualTo(48);
        assertThat(saved.getDesiredTimeMsk()).isEqualTo("21:45");
        assertThat(saved.getLastConfirmAt()).isEqualTo(run);
        assertThat(saved.getLastRunAt()).isEqualTo(run);
    }

    @Test
    void repositoryProvidesTimestampsForSubscriptionsWithoutExplicitHistory() {
        Instant before = Instant.now();
        var sub = subscriptionRepo.saveAndFlush(ChatSubscription.builder()
                .botUserId(BOT_USER_ID).chatRefId(chatRefId).periodHours(24).desiredTimeMsk("10:00")
                .sinceDate(before).status(SubscriptionStatus.ACTIVE).consecutiveFailures(0).build());
        assertThat(sub.getCreatedAt()).isBetween(before, Instant.now());
        assertThat(sub.getUpdatedAt()).isEqualTo(sub.getCreatedAt());
        assertThat(sub.getLastConfirmAt()).isEqualTo(sub.getCreatedAt());
    }

    @Test
    void resumeStartsNewConfirmationWindowEvenAfterOldReminderExpiredWhilePaused() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        Instant oldSent = Instant.now().minusSeconds(72 * 3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        sub.setLastConfirmAt(oldSent.minusSeconds(8 * 86400));
        sub.setConfirmSentAt(oldSent);
        sub.setConfirmToken("old-reminder");
        subscriptionRepo.saveAndFlush(sub);
        subscriptionService.pause(sub.getId());
        subscriptionRepo.flush();
        entityManager.clear();

        Instant before = Instant.now().minusSeconds(1);
        var resumed = subscriptionService.resume(sub.getId());
        assertThat(resumed.getConfirmSentAt()).isNull();
        assertThat(resumed.getConfirmToken()).isNull();
        assertThat(resumed.getLastConfirmAt()).isAfter(before);
        assertThat(subscriptionService.archiveIfStillDue(sub.getId(), oldSent,
                Instant.now().minusSeconds(48 * 3600))).isFalse();
        assertThatThrownBy(() -> subscriptionService.confirmReceived(sub.getId(), "old-reminder"))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void reviewedCreationPreservesPausedSchedulesEvenWithStaleReview() {
        var old = subscriptionService.createReviewed(BOT_USER_ID, chatRefId, 24, "10:00", false, null);
        subscriptionService.pause(old.getId());
        var next = subscriptionService.createReviewed(BOT_USER_ID, chatRefId, 48, "11:00", true, old.getId());
        assertThat(next.isPreserveLinks()).isTrue();
        assertThat(subscriptionService.findById(old.getId()).orElseThrow().getStatus())
                .isEqualTo(SubscriptionStatus.PAUSED);
        subscriptionService.pause(next.getId());
        var third = subscriptionService.createReviewed(BOT_USER_ID, chatRefId, 24, "12:00", false, old.getId());
        assertThat(third.getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscriptionRepo.findAllByBotUserIdAndStatus(BOT_USER_ID, SubscriptionStatus.PAUSED))
                .extracting(ChatSubscription::getId).containsExactlyInAnyOrder(old.getId(), next.getId());
    }

    private void paidOrder(String id, int limit, long expiresOffset, boolean refunded, boolean paid) {
        jdbc.update("""
                INSERT INTO recap_orders(id,owner,price,quota,max_bytes,created,remaining,charge,expires,refunded,schedule_limit)
                VALUES(?,?,10,10,1024,unixepoch(),10,?,unixepoch()+?,?,?)
                """, id, BOT_USER_ID, paid ? id : null, expiresOffset, refunded ? 1 : 0, limit);
    }

    @Test
    void godModeAllowsMoreThanOneHundredSchedulesAndBackgroundDispatch() {
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(?, 'test', 1, 0)", BOT_USER_ID);
        ChatSubscription last = null;
        for (int i = 0; i < 101; i++) {
            last = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        }
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(101);
        entityManager.flush();
        entityManager.clear();
        var current = subscriptionRepo.findById(last.getId()).orElseThrow();
        assertThat(subscriptionService.claimRun(current.getId(), current.getVersion())).isTrue();
        entityManager.clear();
        current = subscriptionRepo.findById(last.getId()).orElseThrow();
        assertThat(subscriptionService.mayDispatchPending(current.getId(), current.getVersion())).isTrue();
        subscriptionService.pause(current.getId());
        subscriptionService.resume(current.getId());
        subscriptionService.archive(current.getId());
        entityManager.flush();
        entityManager.clear();
        current = subscriptionRepo.findById(last.getId()).orElseThrow();
        subscriptionService.restore(current.getId(), BOT_USER_ID, current.getVersion());
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(101);
    }

    @Test
    void revocationKeepsOldestAndDoesNotTagPausesForRenewal() {
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(?, 'test', 1, 1)", BOT_USER_ID);
        var first = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        var second = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        subscriptionService.reconcileAfterGodRevocation(BOT_USER_ID); // stale invocation
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(2);
        jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", BOT_USER_ID);
        subscriptionService.reconcileAfterGodRevocation(BOT_USER_ID);
        assertThat(subscriptionRepo.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        var paused = subscriptionRepo.findById(second.getId()).orElseThrow();
        assertThat(paused.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(paused.getLimitPauseOrder()).isNull();
        assertThatThrownBy(() -> subscriptionService.resume(second.getId()))
                .isInstanceOf(SubscriptionService.ScheduleLimitReached.class);
    }

    @Test
    void historyOnlyRemainsLimitedAndRevocationUsesPaidAllowance() {
        jdbc.update("INSERT INTO export_premium(owner,actor,god_mode,history_access) VALUES(?, 'test', 0, 1)", BOT_USER_ID);
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).unlimited()).isFalse();
        var first = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null))
                .isInstanceOf(SubscriptionService.ScheduleLimitReached.class);
        paidOrder("god-paid", 2, 1000, false, true);
        jdbc.update("UPDATE export_premium SET god_mode=1 WHERE owner=?", BOT_USER_ID);
        var second = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        var third = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        subscriptionService.pause(second.getId());
        var fourth = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        subscriptionService.archive(third.getId());
        var fifth = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        jdbc.update("UPDATE export_premium SET god_mode=0 WHERE owner=?", BOT_USER_ID);
        subscriptionService.reconcileAfterGodRevocation(BOT_USER_ID);
        assertThat(subscriptionRepo.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscriptionRepo.findById(fourth.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscriptionRepo.findById(fifth.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(subscriptionRepo.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(subscriptionRepo.findById(third.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ARCHIVED);
    }

    @Test
    void limitUsesOnlySettledCurrentNonRefundedPeriods() {
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).limit().orElseThrow()).isEqualTo(1);
        paidOrder("unpaid-schedule", 9, 1000, false, false);
        paidOrder("refunded-schedule", 8, 1000, true, true);
        paidOrder("expired-schedule", 7, 0, false, true);
        paidOrder("queued-schedule", 6, 2595600, false, true);
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).limit().orElseThrow()).isEqualTo(1);
        paidOrder("current-schedule", 3, 2591999, false, true);
        paidOrder("other-current-schedule", 2, 1000, false, true);
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).limit().orElseThrow()).isEqualTo(3);
        jdbc.update("UPDATE recap_orders SET refunded=1 WHERE id='current-schedule'");
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).limit().orElseThrow()).isEqualTo(2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 5, 20, 100})
    void activeScheduleBoundaryAndRelease(int limit) {
        if (limit > 1) paidOrder("paid-" + limit, limit, 3600, false, true);
        var first = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        for (int i = 1; i < limit; i++) {
            subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null);
        }
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(limit);
        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 24, "11:00", null))
                .isInstanceOf(SubscriptionService.ScheduleLimitReached.class);
        subscriptionService.pause(first.getId());
        var replacement = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "12:00", null);
        assertThatThrownBy(() -> subscriptionService.resume(first.getId()))
                .isInstanceOf(SubscriptionService.ScheduleLimitReached.class);
        subscriptionService.pause(replacement.getId());
        subscriptionService.resume(first.getId());
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(limit);
        if (limit > 1) {
            jdbc.update("UPDATE recap_orders SET refunded=1 WHERE owner=?", BOT_USER_ID);
            subscriptionService.reconcileScheduleLimits();
            subscriptionService.reconcileScheduleLimits();
            assertThat(subscriptionService.activeCount(BOT_USER_ID)).isOne();
            assertThat(subscriptionService.listForUser(BOT_USER_ID)).hasSize(limit + 1);
        }
    }

    @Test
    void createResumeAndExpiryRespectAllowanceWithoutDeletingSchedules() {
        paidOrder("schedule-upgrade", 2, 1000, false, true);
        var first = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        var second = subscriptionService.create(BOT_USER_ID, chatRefId, 48, "10:00", null);
        assertThatThrownBy(() -> subscriptionService.create(BOT_USER_ID, chatRefId, 72, "11:00", null))
                .isInstanceOf(IllegalStateException.class).hasMessage("SCHEDULE_LIMIT");
        subscriptionService.pause(second.getId());
        subscriptionService.resume(second.getId());
        // The scheduler reads the committed version after the resume transaction.
        entityManager.flush();
        entityManager.clear();
        var current = subscriptionRepo.findById(second.getId()).orElseThrow();
        assertThat(subscriptionService.claimRun(current.getId(), current.getVersion(), Instant.now(), null)).isTrue();
        jdbc.update("UPDATE recap_orders SET expires=unixepoch() WHERE id='schedule-upgrade'");
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionRepo.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        var paused = subscriptionRepo.findById(second.getId()).orElseThrow();
        assertThat(paused.getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(paused.isDispatchPending()).isFalse();
        assertThat(paused.isDispatchRevoked()).isTrue();
        assertThatThrownBy(() -> subscriptionService.resume(second.getId()))
                .isInstanceOf(IllegalStateException.class).hasMessage("SCHEDULE_LIMIT");
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void simultaneousCreatesAndResumesCannotExceedTheFreeLimit() throws Exception {
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> create = () -> {
                start.await();
                try {
                    subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
                    return true;
                } catch (IllegalStateException e) {
                    assertThat(e).hasMessage("SCHEDULE_LIMIT");
                    return false;
                }
            };
            var a = workers.submit(create);
            var b = workers.submit(create);
            start.countDown();
            assertThat(List.of(a.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    b.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            var first = subscriptionRepo.findAllByBotUserIdAndStatus(BOT_USER_ID, SubscriptionStatus.ACTIVE).getFirst();
            subscriptionService.pause(first.getId());
            var second = subscriptionService.create(BOT_USER_ID, chatRefId, 48, "10:00", null);
            subscriptionService.pause(second.getId());
            var resumeStart = new java.util.concurrent.CountDownLatch(1);
            java.util.function.Function<Long, java.util.concurrent.Callable<Boolean>> resume = id -> () -> {
                resumeStart.await();
                try {
                    subscriptionService.resume(id);
                    return true;
                } catch (IllegalStateException e) {
                    assertThat(e).hasMessage("SCHEDULE_LIMIT");
                    return false;
                }
            };
            var c = workers.submit(resume.apply(first.getId()));
            var d = workers.submit(resume.apply(second.getId()));
            resumeStart.countDown();
            assertThat(List.of(c.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    d.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            var current = subscriptionRepo.findAllByBotUserIdAndStatus(BOT_USER_ID, SubscriptionStatus.ACTIVE).getFirst();
            subscriptionService.archive(current.getId());
            long revision = subscriptionRepo.findById(current.getId()).orElseThrow().getVersion();
            var restoreStart = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> restore = () -> {
                restoreStart.await();
                try {
                    subscriptionService.restore(current.getId(), BOT_USER_ID, revision);
                    return true;
                } catch (IllegalStateException e) {
                    assertThat(e).hasMessage("Archived schedule changed");
                    return false;
                }
            };
            var bot = workers.submit(restore);
            var dashboard = workers.submit(restore);
            restoreStart.countDown();
            assertThat(List.of(bot.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    dashboard.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            assertThat(subscriptionRepo.countByBotUserIdAndStatus(BOT_USER_ID, SubscriptionStatus.ACTIVE)).isEqualTo(1);
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS);
            subscriptionRepo.deleteAll(subscriptionRepo.findAllByBotUserId(BOT_USER_ID));
            chatRepo.deleteById(chatRefId);
            botUserRepo.deleteById(BOT_USER_ID);
        }
    }

    @Test
    void pendingDispatchRechecksExpiredAllowanceBeforeSending() {
        paidOrder("pending-upgrade", 2, 1000, false, true);
        subscriptionService.create(BOT_USER_ID, chatRefId, 24, "09:00", null);
        var second = subscriptionService.create(BOT_USER_ID, chatRefId, 48, "10:00", null);
        assertThat(subscriptionService.claimRun(second.getId(), second.getVersion(), Instant.now(), null)).isTrue();
        var pending = subscriptionRepo.findById(second.getId()).orElseThrow();
        jdbc.update("UPDATE recap_orders SET refunded=1 WHERE id='pending-upgrade'");
        assertThat(subscriptionService.mayDispatchPending(second.getId(), pending.getVersion())).isFalse();
        assertThat(subscriptionRepo.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
    }

    @Test
    void restartRetainsAdjustedWindowEvenIfSettingsChange() {
        var sub = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null, true);
        subscriptionRepo.flush();
        Instant end = Instant.now().minusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant from = end.minusSeconds(90000).plusSeconds(1);
        assertThat(subscriptionService.claimRun(sub.getId(), sub.getVersion(), end, from)).isTrue();
        subscriptionService.updateSchedule(BOT_USER_ID, sub.getId(), 48, "11:00");
        subscriptionService.updateLinks(BOT_USER_ID, sub.getId(), false);
        subscriptionRepo.flush();
        entityManager.clear();
        var producer = mock(com.tcleaner.bot.ExportJobProducer.class);
        var scheduler = new SubscriptionScheduler(subscriptionRepo, subscriptionService, producer, chatRepo,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        scheduler.runDueSubscriptions();
        var format = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME.withZone(java.time.ZoneOffset.UTC);
        verify(producer).enqueueSubscription(BOT_USER_ID, BOT_USER_ID, "-100123456789", null,
                format.format(from), format.format(end), sub.getId(), true);
        assertThat(subscriptionRepo.findById(sub.getId()).orElseThrow().isDispatchPending()).isFalse();
    }

    @Test
    void delayedRenewalRestoresOnlyLimitPausesOnce() {
        paidOrder("first", 5, 600, false, true);
        jdbc.update("UPDATE recap_orders SET contract_charge='first' WHERE id='first'");
        jdbc.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES(?,'start','first',unixepoch()+600)", BOT_USER_ID);
        var manual = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "07:00", null);
        subscriptionService.pause(manual.getId());
        var rows = new java.util.ArrayList<ChatSubscription>();
        for (int i=0; i<5; i++) rows.add(subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null));
        long last = rows.getLast().getId();
        subscriptionService.recordRunStarted(last);
        jdbc.update("UPDATE recap_orders SET expires=unixepoch()-1 WHERE id='first'");
        jdbc.update("UPDATE recap_recurring SET expires=(SELECT expires FROM recap_orders WHERE id='first') WHERE owner=?", BOT_USER_ID);
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isOne();
        entityManager.flush();
        entityManager.clear();
        paidOrder("renewal", 5, 2591900, false, true);
        jdbc.update("UPDATE recap_orders SET contract_charge='first' WHERE id='renewal'");
        jdbc.update("UPDATE recap_recurring SET expires=unixepoch()+2591900 WHERE owner=?", BOT_USER_ID);
        subscriptionService.reconcileScheduleLimits();
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(5);
        assertThat(subscriptionService.findById(manual.getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        var restored = subscriptionService.findById(last).orElseThrow();
        assertThat(restored.isDispatchRevoked()).isTrue();
        assertThat(restored.isDispatchPending()).isFalse();
        assertThat(restored.getLastRunAt()).isNotNull();
    }

    @Test
    void historicalPaidContractCannotReduceTheFreeAllowance() {
        jdbc.update("UPDATE recap_plans SET schedule_limit=10 WHERE id='free'");
        paidOrder("old", 5, 800, false, true);
        assertThat(subscriptionService.scheduleAllowance(BOT_USER_ID).limit().orElseThrow()).isEqualTo(10);
    }

    @Test
    void renewalHonorsNewChoicesAndDoesNotWakeOtherContracts() {
        paidOrder("first", 4, 600, false, true);
        jdbc.update("UPDATE recap_orders SET contract_charge='first' WHERE id='first'");
        jdbc.update("INSERT INTO recap_recurring(owner,plan_id,charge,expires) VALUES(?,'start','first',unixepoch()+600)", BOT_USER_ID);
        var rows = new java.util.ArrayList<ChatSubscription>();
        for (int i = 0; i < 4; i++) rows.add(subscriptionService.create(BOT_USER_ID, chatRefId, 24, "10:00", null));
        jdbc.update("UPDATE recap_orders SET expires=unixepoch()-1 WHERE id='first'");
        jdbc.update("UPDATE recap_recurring SET expires=(SELECT expires FROM recap_orders WHERE id='first') WHERE owner=?", BOT_USER_ID);
        subscriptionService.reconcileScheduleLimits();
        subscriptionService.pause(rows.get(1).getId());
        paidOrder("later", 3, 2591900, false, true);
        jdbc.update("UPDATE recap_orders SET contract_charge='other' WHERE id='later'");
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isOne();
        var preferred = subscriptionService.create(BOT_USER_ID, chatRefId, 24, "07:00", null);
        jdbc.update("UPDATE recap_orders SET contract_charge='first' WHERE id='later'");
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(3);
        assertThat(subscriptionService.findById(rows.get(1).getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.PAUSED);
        assertThat(subscriptionService.findById(rows.get(2).getId()).orElseThrow().getStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        subscriptionService.pause(preferred.getId());
        subscriptionService.reconcileScheduleLimits();
        assertThat(subscriptionService.activeCount(BOT_USER_ID)).isEqualTo(2);
    }
}
